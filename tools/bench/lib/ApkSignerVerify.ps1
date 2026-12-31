<#
.SYNOPSIS
    Shared single source of truth for DriveDeck OS APK signature verification, certificate
    SHA-256 pinning, build-tools apksigner.jar discovery, and encoding-safe local.properties
    reading across build.ps1 and tools/bench/02-install-and-smoke.ps1 (ARCH-016, BUG-068, BUG-136).
#>

Set-Variable -Name DriveDeckDefaultExpectedCertSha256 -Scope Script -Value "cf18fdc623588d040a1514fc50677ab29f8dfa3c7bb3629d38d2f77f744601da" -Option ReadOnly -Force -WhatIf:$false

# ARCH-002: dot-source acyclic leaf primitives so ApkSignerVerify.ps1 works standalone with Format-WinArg.
$script:BenchPrimitivesPath = Join-Path $PSScriptRoot "BenchPrimitives.ps1"
if (Test-Path -LiteralPath $script:BenchPrimitivesPath -PathType Leaf) {
    . $script:BenchPrimitivesPath
}

function Get-DriveDeckExpectedCertSha256 {
    param(
        [Alias("RepoRoot")][AllowEmptyString()][AllowNull()][string]$Root = "",
        [AllowEmptyString()][AllowNull()][string]$EnvOverride = $env:DRIVEDECK_EXPECTED_CERT_SHA256
    )
    if (-not [string]::IsNullOrWhiteSpace($EnvOverride)) {
        return $EnvOverride.Trim()
    }
    if (-not [string]::IsNullOrWhiteSpace($Root)) {
        $localPropsPath = Join-Path $Root "local.properties"
        $propPin = Read-JavaPropertiesFileValue -FilePath $localPropsPath -Key "DRIVEDECK_EXPECTED_CERT_SHA256"
        if (-not [string]::IsNullOrWhiteSpace($propPin)) {
            return $propPin.Trim()
        }
    }
    return $script:DriveDeckDefaultExpectedCertSha256
}

function Assert-DriveDeckApkSignerCertPin {
    param(
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$VerifyOutput,
        [AllowEmptyString()][AllowNull()][string]$ExpectedSha256 = ""
    )
    $lines = $VerifyOutput -split '\r?\n'
    $preDnLines = New-Object System.Collections.Generic.List[string]
    $inDn = $false
    foreach ($ln in $lines) {
        if ($ln -match '^\s*DOES\s+NOT\s+VERIFY\b') {
            throw "apksigner output reported 'DOES NOT VERIFY'; refusing to trust APK signature."
        }
        if ($ln -match '(?i)^\s*WARNING:') {
            throw ("apksigner output reported unexpected warning ({0}); refusing to trust APK signature." -f $ln.Trim())
        }
        if ($ln -match '^\s*Verified\s+using\s+v[123]\s+scheme\b[^:]*:\s*(.*?)\s*$') {
            if ($Matches[1] -notmatch '^(?i)true$') {
                throw "apksigner output reported a non-true V1/V2/V3 signature scheme line; refusing to trust APK signature."
            }
        }
        if (-not $inDn -and $ln -match '^\s*Signer\s+#\d+\s+certificate\s+DN:') {
            $inDn = $true
        }
        if (-not $inDn) {
            $preDnLines.Add($ln)
        }
    }
    $preDnHeader = ($preDnLines.ToArray()) -join "`n"

    if ([System.Text.RegularExpressions.Regex]::Matches($preDnHeader, '(?m)^\s*Verifies\s*$').Count -ne 1) {
        throw "apksigner pre-DN header did not confirm exactly one 'Verifies' line; refusing to trust APK signature."
    }
    if ([System.Text.RegularExpressions.Regex]::Matches($preDnHeader, '(?mi)^\s*Verified using v1 scheme \(JAR signing\):\s*true\s*$').Count -ne 1) {
        throw "apksigner pre-DN header did not confirm V1 (JAR) signature scheme = true (required by YT5760B Android 9 Pie)."
    }
    if ([System.Text.RegularExpressions.Regex]::Matches($preDnHeader, '(?mi)^\s*Verified using v2 scheme \(APK Signature Scheme v2\):\s*true\s*$').Count -ne 1) {
        throw "apksigner pre-DN header did not confirm V2 signature scheme = true."
    }
    if ([System.Text.RegularExpressions.Regex]::Matches($preDnHeader, '(?mi)^\s*Verified using v3 scheme \(APK Signature Scheme v3\):\s*true\s*$').Count -ne 1) {
        throw "apksigner pre-DN header did not confirm V3 signature scheme = true."
    }
    $signerCountMatches = [System.Text.RegularExpressions.Regex]::Matches($preDnHeader, '(?mi)^\s*Number of signers:\s*(\d+)\s*$')
    if ($signerCountMatches.Count -ne 1 -or $signerCountMatches[0].Groups[1].Value -ne '1') {
        throw "apksigner pre-DN header must confirm exactly 'Number of signers: 1'; refusing multi-signer or ambiguous APK."
    }
    if ($VerifyOutput -match '(?mi)^\s*Signer\s+#(?!1\b)\d+\b') {
        throw "apksigner output reported unexpected additional signer (#2+); refusing multi-signer APK."
    }
    $digestMatches = [System.Text.RegularExpressions.Regex]::Matches(
        $VerifyOutput,
        '(?mi)^\s*Signer\s+#(\d+)\s+certificate\s+SHA-256\s+digest:\s*([0-9a-fA-F]{64})\s*$'
    )
    if ($digestMatches.Count -ne 1 -or $digestMatches[0].Groups[1].Value -ne '1') {
        throw "apksigner output must include exactly one 'Signer #1 certificate SHA-256 digest'; cannot enforce DRIVEDECK_EXPECTED_CERT_SHA256."
    }
    $parsedSha = $digestMatches[0].Groups[2].Value.ToLowerInvariant()

    if (-not [string]::IsNullOrWhiteSpace($ExpectedSha256)) {
        $expectedClean = $ExpectedSha256.Trim().ToLowerInvariant() -replace ':', ''
        if ($expectedClean -notmatch '^[0-9a-f]{64}\z') {
            throw ("DRIVEDECK_EXPECTED_CERT_SHA256 is not a valid 64-hex fingerprint: '{0}'" -f $ExpectedSha256)
        }
        if ($parsedSha -cne $expectedClean) {
            throw (
                "Signing certificate SHA-256 pin mismatch! Expected '{0}', got '{1}'. " +
                "For custom keystores, set DRIVEDECK_EXPECTED_CERT_SHA256 in the environment or local.properties " +
                "(get your fingerprint via: keytool -list -v -keystore keystore/launcher.keystore -alias hulauncher)."
            ) -f $expectedClean, $parsedSha
        }
    }
    return $parsedSha
}

function Find-DriveDeckApkSignerJar {
    param(
        [Parameter(Mandatory = $true)][Alias("RepoRoot")][string]$Root
    )
    $resolvedRoot = if (Test-DriveDeckSafeLocalPath -Path $Root) {
        Resolve-DriveDeckPsFullPath -Path $Root
    } else {
        return $null
    }
    $sdkRoots = New-Object System.Collections.Generic.List[string]
    $seenRoots = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::OrdinalIgnoreCase)

    $addSdkRoot = {
        param([string]$SdkPath)
        if ([string]::IsNullOrWhiteSpace($SdkPath)) { return }
        $trimmed = $SdkPath.Trim().Trim('"').Trim()
        if ([string]::IsNullOrWhiteSpace($trimmed)) { return }
        if (-not (Test-DriveDeckSafeLocalPath -Path $trimmed)) { return }
        try {
            $fullRoot = Resolve-DriveDeckPsFullPath -Path $trimmed
            if ($seenRoots.Add($fullRoot)) {
                $sdkRoots.Add($fullRoot)
            }
        } catch {
            Write-Verbose ("Ignoring invalid SDK root '{0}': {1}" -f $SdkPath, $_.Exception.Message)
        }
    }

    & $addSdkRoot (Join-Path $resolvedRoot ".android-sdk")
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_HOME)) {
        & $addSdkRoot $env:ANDROID_HOME
    }
    if (-not [string]::IsNullOrWhiteSpace($env:ANDROID_SDK_ROOT)) {
        & $addSdkRoot $env:ANDROID_SDK_ROOT
    }
    $localPropsPath = Join-Path $resolvedRoot "local.properties"
    $propSdkDir = Read-JavaPropertiesFileValue -FilePath $localPropsPath -Key "sdk.dir"
    if (-not [string]::IsNullOrWhiteSpace($propSdkDir)) {
        & $addSdkRoot $propSdkDir
    }
    if (-not [string]::IsNullOrWhiteSpace($env:LOCALAPPDATA)) {
        $laTrim = $env:LOCALAPPDATA.Trim().Trim('"').Trim()
        if (-not [string]::IsNullOrWhiteSpace($laTrim)) {
            try {
                & $addSdkRoot (Join-Path $laTrim "Android\Sdk")
            } catch {
                Write-Verbose ("Ignoring malformed LOCALAPPDATA '{0}': {1}" -f $env:LOCALAPPDATA, $_.Exception.Message)
            }
        }
    }

    $found = New-Object System.Collections.Generic.List[object]
    $sdkRootIdx = 0
    foreach ($sdk in $sdkRoots) {
        $btRoot = Join-Path $sdk "build-tools"
        if ((-not (Test-DriveDeckSafeLocalPath -Path $btRoot)) -or (-not (Test-Path -LiteralPath $btRoot -PathType Container))) {
            $sdkRootIdx++
            continue
        }
        $verDirs = @(Get-ChildItem -LiteralPath $btRoot -Directory -ErrorAction SilentlyContinue)
        foreach ($vd in $verDirs) {
            $jarPath = Join-Path $vd.FullName "lib\apksigner.jar"
            if ((-not (Test-DriveDeckSafeLocalPath -Path $jarPath)) -or (-not (Test-Path -LiteralPath $jarPath -PathType Leaf))) { continue }
            $verToken = ($vd.Name -split '-')[0]
            [System.Version]$parsedVer = $null
            if (-not [System.Version]::TryParse($verToken, [ref]$parsedVer)) {
                $parsedVer = New-Object System.Version(0, 0, 0, 0)
            }
            $isStable = ($vd.Name -notmatch '-')
            $found.Add([PSCustomObject]@{
                Version   = $parsedVer
                IsStable  = $isStable
                RootIndex = $sdkRootIdx
                JarPath   = [System.IO.Path]::GetFullPath($jarPath)
            })
        }
        $sdkRootIdx++
    }

    if ($found.Count -eq 0) {
        return $null
    }
    $best = $found | Sort-Object -Property @{ Expression = { $_.IsStable }; Descending = $true }, @{ Expression = { $_.Version }; Descending = $true }, @{ Expression = { $_.RootIndex }; Ascending = $true } | Select-Object -First 1
    return $best.JarPath
}

if (-not (Test-Path -LiteralPath 'Function:\Invoke-ApkSignatureVerification')) {
    function Invoke-ApkSignatureVerification {
        param(
            [Parameter(Mandatory = $true)][string]$ApkPath,
            [Parameter(Mandatory = $true)][string]$RepoRoot,
            [Parameter(Mandatory = $true)][string]$ExpectedSha256,
            [AllowEmptyString()][AllowNull()][string]$JavaExe = "",
            [AllowEmptyString()][AllowNull()][string]$ApkSignerJar = "",
            [ValidateRange(1, 300)][int]$TimeoutSec = 30,
            [ValidateRange(4096, 16777216)][int]$MaxOutputBytes = 1048576,
            [switch]$EmitOutput
        )
        $validateStrictLocalPath = {
            param(
                [string]$RawPath,
                [string]$Label
            )
            if ([string]::IsNullOrWhiteSpace($RawPath)) {
                throw ("Unsafe {0} path rejected for signature verification: path cannot be empty." -f $Label)
            }
            if (($RawPath -match '[\x00-\x1F\x7F]') -or ($RawPath.IndexOf('"') -ge 0) -or ($RawPath.IndexOf("'") -ge 0)) {
                throw ("Unsafe {0} path rejected for signature verification (quotes or control characters not allowed): '{1}'" -f $Label, $RawPath)
            }
            if (Get-Command Assert-SafeLocalFilePath -ErrorAction SilentlyContinue) {
                return (Assert-SafeLocalFilePath -Path $RawPath)
            }
            if (-not (Test-DriveDeckSafeLocalPath -Path $RawPath)) {
                throw ("Unsafe {0} path rejected for signature verification: '{1}'" -f $Label, $RawPath)
            }
            return (Resolve-DriveDeckPsFullPath -Path $RawPath)
        }

        $resolvedApk = & $validateStrictLocalPath $ApkPath "APK"

        $jarPath = $null
        if ($null -ne $ApkSignerJar -and $ApkSignerJar.Length -gt 0) {
            $jarPath = & $validateStrictLocalPath $ApkSignerJar "ApkSignerJar"
            if (-not (Test-Path -LiteralPath $jarPath -PathType Leaf)) {
                throw ("Specified ApkSignerJar not found: '{0}'" -f $jarPath)
            }
            if ($jarPath -notmatch '(?i)\.jar\z') {
                throw ("Unsafe ApkSignerJar path rejected (must be a .jar file): '{0}'" -f $jarPath)
            }
        } else {
            $discoveredJar = Find-DriveDeckApkSignerJar -Root $RepoRoot
            if ([string]::IsNullOrWhiteSpace($discoveredJar)) {
                throw "apksigner.jar not found in Android SDK build-tools; cannot verify APK signing certificate pin. Install Android SDK build-tools or pass -SkipSignatureVerification for an explicit unsafe override."
            }
            $jarPath = & $validateStrictLocalPath $discoveredJar "ApkSignerJar"
        }

        $resolvedJavaExe = $null
        if ($null -ne $JavaExe -and $JavaExe.Length -gt 0) {
            $resolvedJavaExe = & $validateStrictLocalPath $JavaExe "JavaExe"
            if (-not (Test-Path -LiteralPath $resolvedJavaExe -PathType Leaf)) {
                throw ("Specified JavaExe not found: '{0}'" -f $resolvedJavaExe)
            }
            if ($resolvedJavaExe -notmatch '(?i)\.exe\z') {
                throw ("Unsafe JavaExe path rejected (must be a .exe executable): '{0}'" -f $resolvedJavaExe)
            }
        } else {
            if (-not [string]::IsNullOrWhiteSpace($env:JAVA_HOME)) {
                $jhTrim = $env:JAVA_HOME.Trim().Trim('"').Trim()
                if (-not [string]::IsNullOrWhiteSpace($jhTrim)) {
                    try {
                        $candJava = Join-Path $jhTrim "bin\java.exe"
                        $validatedCandJava = & $validateStrictLocalPath $candJava "JavaExe"
                        if (Test-Path -LiteralPath $validatedCandJava -PathType Leaf) {
                            $resolvedJavaExe = $validatedCandJava
                        }
                    } catch {
                        Write-Verbose ("Ignoring invalid JAVA_HOME '{0}': {1}" -f $env:JAVA_HOME, $_.Exception.Message)
                    }
                }
            }
            if ([string]::IsNullOrWhiteSpace($resolvedJavaExe)) {
                $cmdJava = Get-Command java.exe -ErrorAction SilentlyContinue
                if ($null -ne $cmdJava -and (-not [string]::IsNullOrWhiteSpace($cmdJava.Source))) {
                    try {
                        $resolvedJavaExe = & $validateStrictLocalPath $cmdJava.Source "JavaExe"
                    } catch {
                        Write-Verbose ("Ignoring unsafe PATH java.exe '{0}': {1}" -f $cmdJava.Source, $_.Exception.Message)
                    }
                }
            }
            if ([string]::IsNullOrWhiteSpace($resolvedJavaExe)) {
                throw "java.exe not found (set JAVA_HOME or add java.exe to PATH); cannot run apksigner certificate pin verification."
            }
        }

        $psi = New-Object System.Diagnostics.ProcessStartInfo
        $psi.FileName = $resolvedJavaExe
        # --min-sdk-version 21 enforces V1 (JAR) + V2 + V3 verification on minSdk=26 APKs (matching build.ps1).
        $psi.Arguments = (@("-jar", $jarPath, "verify", "--min-sdk-version", "21", "--verbose", "--print-certs", $resolvedApk) | ForEach-Object { Format-WinArg -Arg $_ }) -join " "
        $psi.UseShellExecute = $false
        $psi.RedirectStandardInput = $true
        $psi.RedirectStandardOutput = $true
        $psi.RedirectStandardError = $true
        $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
        $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8
        $psi.CreateNoWindow = $true

        $proc = New-Object System.Diagnostics.Process
        $proc.StartInfo = $psi
        $hasWin32Native = $null -ne ('DriveDeck.Win32BenchNative' -as [type])
        $jobHandle = [IntPtr]::Zero
        $procStarted = $false
        $rootPid = 0
        $rootCreateFt = [long]0
        $outReader = $null
        $errReader = $null
        $outTask = $null
        $errTask = $null
        $outSb = New-Object System.Text.StringBuilder
        $errSb = New-Object System.Text.StringBuilder
        $outBuf = New-Object char[] 4096
        $errBuf = New-Object char[] 4096
        $outBytesUsed = 0L
        $errBytesUsed = 0L
        $outTruncated = $false
        $errTruncated = $false
        $outEof = $false
        $errEof = $false
        $drainTimedOut = $false

        try {
            if ($hasWin32Native) {
                $jobHandle = [DriveDeck.Win32BenchNative]::CreateKillOnCloseJob()
            }
            [void]$proc.Start()
            $procStarted = $true
            $rootPid = $proc.Id
            if ($hasWin32Native) {
                $rootCreateFt = [DriveDeck.Win32BenchNative]::GetProcessCreationFileTimeUtc($proc.Handle)
                if ($jobHandle -ne [IntPtr]::Zero) {
                    [void][DriveDeck.Win32BenchNative]::AssignProcess($jobHandle, $proc.Handle)
                }
            }
            try { $proc.StandardInput.Close() } catch { Write-Verbose ("Closing apksigner stdin failed: {0}" -f $_.Exception.Message) }

            $outReader = $proc.StandardOutput
            $errReader = $proc.StandardError
            $outTask = $outReader.ReadAsync($outBuf, 0, $outBuf.Length)
            $errTask = $errReader.ReadAsync($errBuf, 0, $errBuf.Length)

            $sw = [System.Diagnostics.Stopwatch]::StartNew()
            $timeoutMs = [long]$TimeoutSec * 1000L
            $postExitDrainMs = 2000L
            $exitedAtMs = -1L

            while ($true) {
                while ((-not $outEof) -and ($null -ne $outTask) -and $outTask.IsCompleted) {
                    if ($outTask.IsFaulted -or $outTask.IsCanceled) {
                        $null = $outTask.Exception
                        $outEof = $true
                        $outTask = $null
                    } else {
                        $nOut = $outTask.Result
                        if ($nOut -gt 0) {
                            if (-not $outTruncated) {
                                $chunkBytes = [long][System.Text.Encoding]::UTF8.GetByteCount($outBuf, 0, $nOut)
                                if (($outBytesUsed + $chunkBytes) -le [long]$MaxOutputBytes) {
                                    [void]$outSb.Append($outBuf, 0, $nOut)
                                    $outBytesUsed += $chunkBytes
                                } else {
                                    $outTruncated = $true
                                    Write-Warning ("apksigner stdout exceeded MaxOutputBytes ({0} bytes); truncating remaining output." -f $MaxOutputBytes)
                                }
                            }
                            $outTask = $outReader.ReadAsync($outBuf, 0, $outBuf.Length)
                        } else {
                            $outEof = $true
                            $outTask = $null
                        }
                    }
                }
                while ((-not $errEof) -and ($null -ne $errTask) -and $errTask.IsCompleted) {
                    if ($errTask.IsFaulted -or $errTask.IsCanceled) {
                        $null = $errTask.Exception
                        $errEof = $true
                        $errTask = $null
                    } else {
                        $nErr = $errTask.Result
                        if ($nErr -gt 0) {
                            if (-not $errTruncated) {
                                $chunkBytes = [long][System.Text.Encoding]::UTF8.GetByteCount($errBuf, 0, $nErr)
                                if (($errBytesUsed + $chunkBytes) -le [long]$MaxOutputBytes) {
                                    [void]$errSb.Append($errBuf, 0, $nErr)
                                    $errBytesUsed += $chunkBytes
                                } else {
                                    $errTruncated = $true
                                    Write-Warning ("apksigner stderr exceeded MaxOutputBytes ({0} bytes); truncating remaining output." -f $MaxOutputBytes)
                                }
                            }
                            $errTask = $errReader.ReadAsync($errBuf, 0, $errBuf.Length)
                        } else {
                            $errEof = $true
                            $errTask = $null
                        }
                    }
                }

                $hasExited = $proc.HasExited
                if ($hasExited -and $outEof -and $errEof) {
                    break
                }

                $elapsed = $sw.ElapsedMilliseconds
                if (-not $hasExited) {
                    if ($elapsed -ge $timeoutMs) {
                        throw ("apksigner verification timed out after {0}s." -f $TimeoutSec)
                    }
                    $waitStep = [int][Math]::Min(50L, [Math]::Max(1L, $timeoutMs - $elapsed))
                } else {
                    if ($exitedAtMs -lt 0L) { $exitedAtMs = $elapsed }
                    $drainElapsed = $elapsed - $exitedAtMs
                    if ($drainElapsed -ge $postExitDrainMs) {
                        $drainTimedOut = $true
                        Write-Warning ("apksigner stream drain did not reach EOF within {0}ms after exit." -f $postExitDrainMs)
                        break
                    }
                    $waitStep = [int][Math]::Min(50L, [Math]::Max(1L, $postExitDrainMs - $drainElapsed))
                }

                $pending = New-Object 'System.Collections.Generic.List[System.Threading.Tasks.Task]'
                if ((-not $outEof) -and ($null -ne $outTask)) { $pending.Add($outTask) }
                if ((-not $errEof) -and ($null -ne $errTask)) { $pending.Add($errTask) }
                if ($pending.Count -gt 0) {
                    try { [void][System.Threading.Tasks.Task]::WaitAny($pending.ToArray(), $waitStep) } catch { Write-Verbose ("WaitAny on apksigner stream tasks failed: {0}" -f $_.Exception.Message) }
                } else {
                    [void]$proc.WaitForExit($waitStep)
                }
            }

            [void]$proc.WaitForExit(1000)
            $stdOut = $outSb.ToString()
            $stdErr = $errSb.ToString()
            $combined = if ([string]::IsNullOrWhiteSpace($stdErr)) { $stdOut } else { $stdOut + "`n" + $stdErr }
            if ($proc.ExitCode -ne 0) {
                throw ("apksigner verify failed (exit {0}): {1}" -f $proc.ExitCode, $combined.Trim())
            }
            if ($drainTimedOut) {
                throw "apksigner verification failed: stdout/stderr stream drain timed out after process exit."
            }
            if ($outTruncated -or $errTruncated) {
                throw ("apksigner verification failed: output exceeded MaxOutputBytes ({0} bytes; stdoutTruncated={1}, stderrTruncated={2}); refusing to trust truncated verification output." -f $MaxOutputBytes, $outTruncated, $errTruncated)
            }
            if ($EmitOutput -and (-not [string]::IsNullOrWhiteSpace($combined))) {
                $combined.TrimEnd() | Out-Host
            }
            # Filter only benign JDK 24+ Conscrypt native-access stderr notices; reject ALL apksigner warnings (SEC-005).
            $errNonJvmWarn = @(
                ($stdErr -split '\r?\n') | Where-Object {
                    ($_ -match '(?i)^\s*WARNING:') -and
                    ($_ -notmatch '(?i)^\s*WARNING:\s*(?:A restricted method in java\.lang\.System has been called|java\.lang\.System::loadLibrary has been called by org\.conscrypt\.|Use --enable-native-access=ALL-UNNAMED|Restricted methods will be blocked in a future release)')
                }
            )
            if ($errNonJvmWarn.Count -gt 0) {
                throw ("apksigner stderr reported unexpected warning ({0}); refusing to trust APK signature." -f ($errNonJvmWarn -join ' | ').Trim())
            }
            return (Assert-DriveDeckApkSignerCertPin -VerifyOutput $stdOut -ExpectedSha256 $ExpectedSha256)
        } finally {
            if ($procStarted) {
                try {
                    if ($hasWin32Native -and $jobHandle -ne [IntPtr]::Zero) {
                        [DriveDeck.Win32BenchNative]::TerminateAndCloseJob($jobHandle)
                        $jobHandle = [IntPtr]::Zero
                    }
                    if ($hasWin32Native -and $rootPid -gt 0) {
                        [DriveDeck.Win32BenchNative]::KillProcessTreeVerified($rootPid, $rootCreateFt)
                    }
                    if (-not $proc.HasExited) {
                        $proc.Kill()
                        [void]$proc.WaitForExit(2000)
                    }
                } catch {
                    Write-Verbose ("Failed to terminate apksigner process tree in finally: {0}" -f $_.Exception.Message)
                }
            } elseif ($hasWin32Native -and $jobHandle -ne [IntPtr]::Zero) {
                try { [DriveDeck.Win32BenchNative]::CloseJob($jobHandle) } catch { Write-Verbose ("Closing unused apksigner job handle failed: {0}" -f $_.Exception.Message) }
                $jobHandle = [IntPtr]::Zero
            }
            if ($null -ne $outReader) { try { $outReader.Close() } catch { Write-Verbose "Closing apksigner stdout reader failed." } }
            if ($null -ne $errReader) { try { $errReader.Close() } catch { Write-Verbose "Closing apksigner stderr reader failed." } }
            if ($null -ne $outTask) {
                try { [void]$outTask.Wait(1000) } catch { Write-Verbose "Observing apksigner stdout task failed." }
                try { $null = $outTask.Exception } catch { Write-Verbose "Observing apksigner stdout exception failed." }
            }
            if ($null -ne $errTask) {
                try { [void]$errTask.Wait(1000) } catch { Write-Verbose "Observing apksigner stderr task failed." }
                try { $null = $errTask.Exception } catch { Write-Verbose "Observing apksigner stderr exception failed." }
            }
            try { $proc.Dispose() } catch { Write-Verbose "Failed to dispose apksigner process." }
        }
    }
}
