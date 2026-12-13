<#
.SYNOPSIS
    Reversible rollback engine for 03-debloat.ps1.
    Validates manifest schema/status/serial/anti-tampering/DoS bounds and restores mutations
    in safe dependency order: 5 (dexopt) -> 1 (packages + verify) -> 4 (IME) -> 3 (lockdown) -> 2 (settings),
    so re-enabled Category A packages (e.g., Google Voice Typing) are registered before IME restoration (BUG-074).
#>

function Invoke-DebloatRollbackDexopt {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$DeviceSerial,
        [Parameter(Mandatory = $true)][object]$Manifest,
        [Parameter(Mandatory = $true)][bool]$IsIncompleteStatus
    )
    $resetCount = 0
    $failed = New-Object System.Collections.Generic.List[string]
    $limits = Get-DebloatCatalogLimitMap
    $applyOptBool = Read-StrictJsonBool -Object $Manifest -PropertyName "applyOptimizeDailyApps" -DefaultValue $false
    if (-not $applyOptBool.Valid) {
        $failed.Add("applyOptimizeDailyApps (non-boolean)")
        Write-Warning "  [DEXOPT REJECTED] Field 'applyOptimizeDailyApps' in rollback manifest is not a JSON boolean."
    }
    $manifestApplyOptimize = $applyOptBool.Valid -and $applyOptBool.Value
    $dexoptList = New-Object System.Collections.Generic.List[string]
    $dexoptSeen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    $rawBoundsOk = $true
    if ($applyOptBool.Valid) {
        $rawCompiled = @(if ($null -ne $Manifest.PSObject.Properties['dailyAppsCompiled'] -and $null -ne $Manifest.dailyAppsCompiled) { $Manifest.dailyAppsCompiled })
        $rawPlanned = @(if ($IsIncompleteStatus -and $manifestApplyOptimize -and $null -ne $Manifest.PSObject.Properties['dailyAppsPlannedToOptimize'] -and $null -ne $Manifest.dailyAppsPlannedToOptimize) { $Manifest.dailyAppsPlannedToOptimize })
        if ($rawCompiled.Count -gt $limits.MaxOptimizeDailyApps -or $rawPlanned.Count -gt $limits.MaxOptimizeDailyApps) {
            $rawBoundsOk = $false
            $failed.Add("dailyApps (exceeds catalog maximum)")
            Write-Warning ("  [DEXOPT REJECTED] Rollback manifest dexopt list exceeds catalog maximum ({0})." -f $limits.MaxOptimizeDailyApps)
        }
        if ($rawBoundsOk) {
            foreach ($item in $rawCompiled) {
                if ($null -ne $item -and $dexoptSeen.Add([string]$item)) { $dexoptList.Add([string]$item) }
            }
            foreach ($item in $rawPlanned) {
                if ($null -ne $item -and $dexoptSeen.Add([string]$item)) { $dexoptList.Add([string]$item) }
            }
        }
    }
    foreach ($optPkg in $dexoptList) {
        if ([string]::IsNullOrWhiteSpace($optPkg)) { continue }
        if (($optPkg -notmatch '^[A-Za-z0-9_.]+\z') -or (-not (Test-DebloatDailyOptimizePackageAllowed -PackageName $optPkg))) {
            $failed.Add(("{0} (rejected)" -f $optPkg))
            continue
        }
        $rstRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command ("cmd package compile --reset {0}" -f (Format-PosixSingleQuoted -Value $optPkg)) -TimeoutSec 120 -AllowNonZero
        if (Test-AdbShellMutationSucceeded -Result $rstRes) {
            $resetCount++
            Write-Host ("  [DEXOPT RESET] {0}" -f $optPkg) -ForegroundColor Green
        } else {
            $failed.Add($optPkg)
            Write-Warning ("  [DEXOPT FAIL]  {0} compile --reset: {1}" -f $optPkg, $rstRes.Combined.Trim())
        }
    }
    return [PSCustomObject]@{ Count = $resetCount; Failed = $failed }
}

function Invoke-DebloatRollbackIme {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$DeviceSerial,
        [Parameter(Mandatory = $true)][object]$Manifest,
        [Parameter(Mandatory = $true)][bool]$IsIncompleteStatus
    )
    $restoredIme = 0
    $failedImeRollback = New-Object System.Collections.Generic.List[string]
    $imeCfg = Get-DebloatImeCatalogConfig
    $applyImeBool = Read-StrictJsonBool -Object $Manifest -PropertyName "applySwitchToAospIme" -DefaultValue $false
    if (-not $applyImeBool.Valid) {
        $failedImeRollback.Add("applySwitchToAospIme (non-boolean)")
        Write-Warning "  [IME REJECTED] Field 'applySwitchToAospIme' in rollback manifest is not a JSON boolean."
    }
    $manifestApplyIme = $applyImeBool.Valid -and $applyImeBool.Value
    $imeComponentPattern = '[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)+/(?:\.?[A-Za-z_$][A-Za-z0-9_$]*(?:\.[A-Za-z_$][A-Za-z0-9_$]*)*)'
    $imeSingleRegex = ('^{0}\z' -f $imeComponentPattern)
    $imeEnabledListRegex = ('^{0}(?:;-?\d+)*(?::{0}(?:;-?\d+)*)*\z' -f $imeComponentPattern)
    $imeProp = $Manifest.PSObject.Properties['imeChange']
    if ($null -ne $imeProp -and $null -ne $imeProp.Value) {
        if (-not ($imeProp.Value -is [System.Management.Automation.PSCustomObject])) {
            $failedImeRollback.Add("invalid_imeChange (not a JSON object)")
            Write-Warning "  [IME REJECTED] imeChange in rollback manifest must be a JSON object."
        } elseif ($applyImeBool.Valid) {
            $imeRec = $imeProp.Value
            $aospAvailB = Read-StrictJsonBool -Object $imeRec -PropertyName "aospAvailable" -DefaultValue $true
            $gbDisB = Read-StrictJsonBool -Object $imeRec -PropertyName "gboardDisabledByScript" -DefaultValue $false
            $imeSwB = Read-StrictJsonBool -Object $imeRec -PropertyName "imeSwitched" -DefaultValue $false
            $origDefUnsetB = Read-StrictJsonBool -Object $imeRec -PropertyName "originalDefaultImeWasUnset" -DefaultValue $false
            $origEnUnsetB = Read-StrictJsonBool -Object $imeRec -PropertyName "originalEnabledImesWasUnset" -DefaultValue $false
            $imeBoolErrors = $false
            foreach ($bCheck in @(
                @{ Name = "aospAvailable"; Res = $aospAvailB },
                @{ Name = "gboardDisabledByScript"; Res = $gbDisB },
                @{ Name = "imeSwitched"; Res = $imeSwB },
                @{ Name = "originalDefaultImeWasUnset"; Res = $origDefUnsetB },
                @{ Name = "originalEnabledImesWasUnset"; Res = $origEnUnsetB }
            )) {
                if (-not $bCheck.Res.Valid) {
                    $failedImeRollback.Add(("{0} (non-boolean)" -f $bCheck.Name))
                    Write-Warning ("  [IME REJECTED] Field '{0}' in imeChange is not a JSON boolean." -f $bCheck.Name)
                    $imeBoolErrors = $true
                }
            }

            # BUG-079: Strictly validate gboardPackage against expected Gboard catalog constant;
            # any tampered/invalid gboardPackage MUST abort IME overwrite to protect active AOSP IME.
            $gbProp = $imeRec.PSObject.Properties['gboardPackage']
            $gbPkgValid = $true
            $gbPkg = $imeCfg.GboardPackage
            if ($null -ne $gbProp) {
                if ((-not ($gbProp.Value -is [string])) -or ($gbProp.Value -cne $imeCfg.GboardPackage)) {
                    $gbPkgValid = $false
                    $failedImeRollback.Add(("invalid_gboardPackage ({0})" -f $gbProp.Value))
                    Write-Warning ("  [IME REJECTED] Tampered gboardPackage in rollback manifest: '{0}'; aborting IME overwrite to preserve active AOSP IME." -f $gbProp.Value)
                } else {
                    $gbPkg = [string]$gbProp.Value
                }
            }

            if (-not $imeBoolErrors -and $gbPkgValid) {
                $aospAvail = $aospAvailB.Value
                $targetImeVal = if ($null -ne $imeRec.PSObject.Properties['targetIme'] -and ($imeRec.targetIme -is [string])) { [string]$imeRec.targetIme } else { $imeCfg.AospImeId }
                $gbDisabled = $gbDisB.Value
                $gbPreState = if ($null -ne $imeRec.PSObject.Properties['gboardPreState'] -and ($imeRec.gboardPreState -is [string])) { [string]$imeRec.gboardPreState } else { "" }

                # BUG-143: Validate originalDefaultIme & originalEnabledImes types BEFORE any mutation
                $origImeProp = $imeRec.PSObject.Properties['originalDefaultIme']
                $origIme = $null
                if ($null -ne $origImeProp) { $origIme = $origImeProp.Value }
                $origImeUnset = $origDefUnsetB.Value
                $origImeTypeError = (-not $origImeUnset) -and ($null -ne $origIme) -and (-not ($origIme -is [string]))
                if ($origImeTypeError) {
                    $failedImeRollback.Add("invalid_default_ime (non-string)")
                    Write-Warning "  [IME REJECTED] originalDefaultIme in rollback manifest must be a string; aborting IME mutations."
                }

                $origEnImesProp = $imeRec.PSObject.Properties['originalEnabledImes']
                $origEnImes = $null
                if ($null -ne $origEnImesProp) { $origEnImes = $origEnImesProp.Value }
                $origEnTypeError = (-not $origEnUnsetB.Value) -and ($null -ne $origEnImes) -and (-not ($origEnImes -is [string]))
                if ($origEnTypeError) {
                    $failedImeRollback.Add("invalid_enabled_imes (non-string)")
                    Write-Warning "  [IME REJECTED] originalEnabledImes in rollback manifest must be a string; aborting IME mutations."
                }

                if ((-not $origImeTypeError) -and (-not $origEnTypeError)) {
                    $gboardEnableSucceeded = $false
                    $gboardEnableFailed = $false
                    if ($gbDisabled -or ($IsIncompleteStatus -and $manifestApplyIme -and $aospAvail -and $gbPreState -ceq "enabled")) {
                        $gbEnRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command ("pm enable --user 0 {0}" -f (Format-PosixSingleQuoted -Value $gbPkg)) -TimeoutSec 30 -AllowNonZero
                        if ($gbEnRes.ExitCode -eq 0 -and ($gbEnRes.Combined -match 'new state:\s*enabled')) {
                            $gboardEnableSucceeded = $true
                            $restoredIme++
                            Write-Host ("  [IME RESTORED] Re-enabled {0}" -f $gbPkg) -ForegroundColor Green
                            $immsReady = Wait-ImePackageRegistered -AdbPath $AdbPath -Serial $DeviceSerial -PackageName $gbPkg -MaxAttempts 5 -DelayMs 300
                            if (-not $immsReady) {
                                Write-Warning ("  [IME WARN]     IMMS did not list '{0}' in 'ime list -a -s' after settle poll; proceeding with restore attempts." -f $gbPkg)
                            }
                        } else {
                            $gboardEnableFailed = $true
                            $failedImeRollback.Add("enable_gboard")
                            Write-Warning ("  [IME FAIL]     Failed to re-enable {0}; aborting enabled_input_methods/default_input_method overwrite so AOSP LatinIME remains active: {1}" -f $gbPkg, $gbEnRes.Combined.Trim())
                        }
                    }

                    $imeSwitched = $imeSwB.Value
                    $imeHadDelta = $origImeUnset -or ($null -eq $origIme) -or (($origIme -is [string]) -and ($origIme -cne $targetImeVal))
                    $shouldRestoreDefaultIme = $imeSwitched -or ($IsIncompleteStatus -and $manifestApplyIme -and $aospAvail -and $imeHadDelta)
                    $shouldRestoreEnabledImes = $shouldRestoreDefaultIme -or $gboardEnableSucceeded

                    if ((-not $gboardEnableFailed) -and ($shouldRestoreEnabledImes -or $shouldRestoreDefaultIme)) {
                        $allowedImePackages = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
                        [void]$allowedImePackages.Add($imeCfg.AospImePackage)
                        [void]$allowedImePackages.Add($imeCfg.GboardPackage)
                        # BUG-143: Reference-boxed state so scriptblock memoization persists across child scopes
                        $imeQueryState = @{ Queried = $false }
                        $testAllowedImePkg = {
                            param([string]$PkgName)
                            if ([string]::IsNullOrEmpty($PkgName)) { return $false }
                            if ($allowedImePackages.Contains($PkgName)) { return $true }
                            if (-not $imeQueryState.Queried) {
                                $imeQueryState.Queried = $true
                                $imeListRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command "ime list -a -s" -TimeoutSec 20 -AllowNonZero
                                if ($imeListRes.ExitCode -eq 0 -and $null -ne $imeListRes.Lines) {
                                    foreach ($imeLine in $imeListRes.Lines) {
                                        $trimmedIme = if ($null -eq $imeLine) { "" } else { $imeLine.Trim() }
                                        if ($trimmedIme -cmatch $imeSingleRegex) {
                                            $slashIdx = $trimmedIme.IndexOf('/')
                                            if ($slashIdx -gt 0) {
                                                [void]$allowedImePackages.Add($trimmedIme.Substring(0, $slashIdx))
                                            }
                                        }
                                    }
                                }
                            }
                            return $allowedImePackages.Contains($PkgName)
                        }

                        # Pre-validate default IME syntax, registration, and Gboard live enabled state BEFORE mutating enabled_input_methods (BUG-079 + BUG-143)
                        $defaultImeAction = "none"
                        $defaultImeValidatedStr = ""
                        $defaultImeInvalid = $false
                        if ($shouldRestoreDefaultIme) {
                            if ($origImeUnset -or $null -eq $origIme -or ([string]::IsNullOrWhiteSpace([string]$origIme) -or [string]$origIme -ceq "null")) {
                                $defaultImeAction = "delete"
                            } else {
                                $origImeStr = [string]$origIme
                                if ($origImeStr.Length -gt 512) {
                                    $defaultImeInvalid = $true
                                    $failedImeRollback.Add("invalid_default_ime (exceeds 512 chars)")
                                    Write-Warning "  [IME REJECTED] originalDefaultIme in rollback manifest exceeds 512 characters."
                                } elseif ($origImeStr -cnotmatch $imeSingleRegex) {
                                    $defaultImeInvalid = $true
                                    $failedImeRollback.Add(("invalid_default_ime ({0})" -f $origImeStr))
                                    Write-Warning ("  [IME REJECTED] Invalid originalDefaultIme in rollback manifest: '{0}'" -f $origImeStr)
                                } else {
                                    $origImePkg = $origImeStr.Substring(0, $origImeStr.IndexOf('/'))
                                    if (-not (& $testAllowedImePkg $origImePkg)) {
                                        $defaultImeInvalid = $true
                                        $failedImeRollback.Add(("invalid_default_ime (unknown package '{0}')" -f $origImePkg))
                                        Write-Warning ("  [IME REJECTED] Unknown or unregistered IME package in originalDefaultIme: '{0}'" -f $origImePkg)
                                    } elseif (($origImePkg -ceq $imeCfg.GboardPackage) -and (-not $gboardEnableSucceeded)) {
                                        # BUG-079: Verify Gboard is actually enabled on device before switching away from AOSP IME
                                        $enabledPkgsForIme = Get-DevicePackageList -AdbPath $AdbPath -Serial $DeviceSerial -Filter "enabled"
                                        if ($enabledPkgsForIme -cnotcontains $imeCfg.GboardPackage) {
                                            $defaultImeInvalid = $true
                                            $failedImeRollback.Add("gboard_not_enabled")
                                            Write-Warning ("  [IME REJECTED] Refusing to switch default IME to '{0}' because '{1}' is not enabled on device; preserving active AOSP IME." -f $origImeStr, $imeCfg.GboardPackage)
                                        } else {
                                            $defaultImeAction = "set"
                                            $defaultImeValidatedStr = $origImeStr
                                        }
                                    } else {
                                        $defaultImeAction = "set"
                                        $defaultImeValidatedStr = $origImeStr
                                    }
                                }
                            }
                        }

                        if (-not $defaultImeInvalid) {
                            if ($shouldRestoreEnabledImes) {
                                if ($origEnUnsetB.Present -and $origEnUnsetB.Value) {
                                    $enDelCmd = Format-AndroidSettingDeleteCommand -Namespace "secure" -Key "enabled_input_methods"
                                    $enDelRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command $enDelCmd -TimeoutSec 20 -AllowNonZero
                                    if (Test-AdbShellMutationSucceeded -Result $enDelRes) {
                                        $restoredIme++
                                        Write-Host "  [IME RESTORED] Deleted secure/enabled_input_methods (restored unset state)" -ForegroundColor Green
                                    } else {
                                        $failedImeRollback.Add("delete_enabled_imes")
                                        Write-Warning ("  [IME FAIL]     Could not delete enabled_input_methods: {0}" -f $enDelRes.Combined.Trim())
                                    }
                                } elseif ((-not $origEnUnsetB.Value) -and ($null -ne $origEnImes)) {
                                    $origEnImesStr = [string]$origEnImes
                                    if ((-not [string]::IsNullOrWhiteSpace($origEnImesStr)) -and ($origEnImesStr -cne "null")) {
                                        if ($origEnImesStr.Length -gt 512) {
                                            $failedImeRollback.Add("invalid_enabled_imes (exceeds 512 chars)")
                                            Write-Warning "  [IME REJECTED] originalEnabledImes in rollback manifest exceeds 512 characters."
                                        } elseif ($origEnImesStr -cnotmatch $imeEnabledListRegex) {
                                            $failedImeRollback.Add("invalid_enabled_imes")
                                            Write-Warning ("  [IME REJECTED] Invalid originalEnabledImes in rollback manifest: '{0}'" -f $origEnImesStr)
                                        } else {
                                            $allEnPkgsAllowed = $true
                                            foreach ($enEntry in ($origEnImesStr -split ':')) {
                                                $enComp = ($enEntry -split ';', 2)[0]
                                                $enSlash = $enComp.IndexOf('/')
                                                $enPkg = if ($enSlash -gt 0) { $enComp.Substring(0, $enSlash) } else { "" }
                                                if (-not (& $testAllowedImePkg $enPkg)) {
                                                    $allEnPkgsAllowed = $false
                                                    $failedImeRollback.Add(("invalid_enabled_imes (unknown package '{0}')" -f $enPkg))
                                                    Write-Warning ("  [IME REJECTED] Unknown or unregistered IME package in originalEnabledImes: '{0}'" -f $enPkg)
                                                    break
                                                }
                                            }
                                            if ($allEnPkgsAllowed) {
                                                $enPutCmd = Format-AndroidSettingPutCommand -Namespace "secure" -Key "enabled_input_methods" -Value $origEnImesStr
                                                $enPutRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command $enPutCmd -TimeoutSec 20 -AllowNonZero
                                                if (Test-AdbShellMutationSucceeded -Result $enPutRes) {
                                                    $restoredIme++
                                                    Write-Host "  [IME RESTORED] secure/enabled_input_methods restored" -ForegroundColor Green
                                                } else {
                                                    $failedImeRollback.Add("restore_enabled_imes")
                                                    Write-Warning ("  [IME FAIL]     Could not restore enabled_input_methods: {0}" -f $enPutRes.Combined.Trim())
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if ($defaultImeAction -ceq "delete") {
                                $delCmd = Format-AndroidSettingDeleteCommand -Namespace "secure" -Key "default_input_method"
                                $delRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command $delCmd -TimeoutSec 20 -AllowNonZero
                                if (Test-AdbShellMutationSucceeded -Result $delRes) {
                                    $restoredIme++
                                    Write-Host "  [IME RESTORED] Deleted secure/default_input_method (restored unset state)" -ForegroundColor Green
                                } else {
                                    $failedImeRollback.Add("delete_default_ime")
                                    Write-Warning ("  [IME FAIL]     Could not delete default_input_method: {0}" -f $delRes.Combined.Trim())
                                }
                            } elseif ($defaultImeAction -ceq "set") {
                                $quotedOrigIme = Format-PosixSingleQuoted -Value $defaultImeValidatedStr
                                $imeErrPat = '(?mi)(Error|Unknown id|Exception|cannot be selected|not enabled|Failed|Invalid|Bad|Usage:|SecurityException|Permission Denial)'
                                $imeSetOk = $false
                                for ($imeAttempt = 1; $imeAttempt -le 3; $imeAttempt++) {
                                    [void](Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command ("ime enable {0}" -f $quotedOrigIme) -TimeoutSec 20 -AllowNonZero)
                                    $setOrigRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command ("ime set {0}" -f $quotedOrigIme) -TimeoutSec 20 -AllowNonZero
                                    if ((Test-AdbShellMutationSucceeded -Result $setOrigRes) -and ($setOrigRes.Combined -notmatch $imeErrPat)) {
                                        $imeSetOk = $true
                                        break
                                    }
                                    if ($imeAttempt -lt 3) {
                                        Start-Sleep -Milliseconds 500
                                    }
                                }
                                if ($imeSetOk) {
                                    $restoredIme++
                                    Write-Host ("  [IME RESTORED] default_input_method = {0}" -f $defaultImeValidatedStr) -ForegroundColor Green
                                } else {
                                    $putCmd = Format-AndroidSettingPutCommand -Namespace "secure" -Key "default_input_method" -Value $defaultImeValidatedStr
                                    $putRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command $putCmd -TimeoutSec 20 -AllowNonZero
                                    if (Test-AdbShellMutationSucceeded -Result $putRes) {
                                        $restoredIme++
                                        Write-Host ("  [IME RESTORED] default_input_method = {0} (via settings put)" -f $defaultImeValidatedStr) -ForegroundColor Green
                                    } else {
                                        $failedImeRollback.Add("restore_default_ime")
                                        Write-Warning ("  [IME FAIL]     Could not restore default_input_method='{0}': {1}" -f $defaultImeValidatedStr, $putRes.Combined.Trim())
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    return [PSCustomObject]@{ Count = $restoredIme; Failed = $failedImeRollback }
}

function Invoke-DebloatRollbackLockdown {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$DeviceSerial,
        [Parameter(Mandatory = $true)][object]$Manifest,
        [Parameter(Mandatory = $true)][bool]$IsIncompleteStatus
    )
    $restoredLockdown = 0
    $failedLockdownRollback = New-Object System.Collections.Generic.List[string]
    $limits = Get-DebloatCatalogLimitMap
    # BUG-078: 'never' is NOT a valid settable Android standby-bucket; only active/working_set/frequent/rare may be emitted
    $allowedBuckets = @("active", "working_set", "frequent", "rare")
    $allowedModes = @("allow", "ignore", "deny", "default")
    $applyLockdownBool = Read-StrictJsonBool -Object $Manifest -PropertyName "applyBackgroundLockdown" -DefaultValue $false
    if (-not $applyLockdownBool.Valid) {
        $failedLockdownRollback.Add("applyBackgroundLockdown (non-boolean)")
        Write-Warning "  [LOCKDOWN REJECTED] Field 'applyBackgroundLockdown' in rollback manifest is not a JSON boolean."
    }
    $manifestApplyLockdown = $applyLockdownBool.Valid -and $applyLockdownBool.Value
    $hasLockdown = $applyLockdownBool.Valid -and ($null -ne $Manifest.PSObject.Properties['backgroundLockdownChanges']) -and ($null -ne $Manifest.backgroundLockdownChanges)
    if ($hasLockdown) {
        $rawEntries = @($Manifest.backgroundLockdownChanges)
        # SEC-027: Enforce catalog entry-count cap before iterating to prevent DoS ADB loops
        if ($rawEntries.Count -gt $limits.MaxLockdownPackages) {
            $failedLockdownRollback.Add(("backgroundLockdownChanges (count {0} exceeds catalog max {1})" -f $rawEntries.Count, $limits.MaxLockdownPackages))
            Write-Warning ("  [LOCKDOWN REJECTED] backgroundLockdownChanges contains {0} entries (catalog maximum is {1}); refusing DoS manifest." -f $rawEntries.Count, $limits.MaxLockdownPackages)
            return [PSCustomObject]@{ Count = $restoredLockdown; Failed = $failedLockdownRollback }
        }
        $seenLockdownPkgs = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
        foreach ($lrec in $rawEntries) {
            if ($null -eq $lrec -or (-not ($lrec -is [System.Management.Automation.PSCustomObject]))) {
                $failedLockdownRollback.Add("<invalid> (non-object lockdown entry)")
                Write-Warning "  [LOCKDOWN REJECTED] Non-object entry in backgroundLockdownChanges."
                continue
            }
            $pkg = if ($null -ne $lrec.PSObject.Properties['package'] -and ($lrec.package -is [string])) { [string]$lrec.package } else { "" }
            if (($pkg -notmatch '^[A-Za-z0-9_.]+\z') -or (Test-DebloatLockdownPackageProtected -PackageName $pkg) -or (-not (Test-DebloatLockdownPackageAllowed -PackageName $pkg))) {
                $failedLockdownRollback.Add(("{0} (rejected package)" -f $pkg))
                Write-Warning ("  [LOCKDOWN REJECTED] Invalid, protected, or non-allowlisted package in manifest: '{0}'" -f $pkg)
                continue
            }
            if (-not $seenLockdownPkgs.Add($pkg)) {
                $failedLockdownRollback.Add(("{0} (duplicate lockdown entry)" -f $pkg))
                Write-Warning ("  [LOCKDOWN REJECTED] Duplicate lockdown entry for package '{0}'." -f $pkg)
                continue
            }
            $quotedPkg = Format-PosixSingleQuoted -Value $pkg

            # Restore AppOps first (strictly deduplicated, bounded, and COARSE_LOCATION strictly LAST per package)
            if ($null -ne $lrec.PSObject.Properties['appOps'] -and $null -ne $lrec.appOps) {
                $rawAppOps = @($lrec.appOps)
                if ($rawAppOps.Count -gt $limits.MaxLockdownAppOpsPerPackage) {
                    $failedLockdownRollback.Add(("{0}:appOps (count {1} exceeds max {2})" -f $pkg, $rawAppOps.Count, $limits.MaxLockdownAppOpsPerPackage))
                    Write-Warning ("  [LOCKDOWN REJECTED] appOps for '{0}' has {1} entries (max {2})." -f $pkg, $rawAppOps.Count, $limits.MaxLockdownAppOpsPerPackage)
                    continue
                }
                $nonLocationOps = New-Object System.Collections.Generic.List[object]
                $locationOps = New-Object System.Collections.Generic.List[object]
                $seenOps = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
                foreach ($rawOp in $rawAppOps) {
                    if ($null -eq $rawOp -or (-not ($rawOp -is [System.Management.Automation.PSCustomObject])) -or
                        $null -eq $rawOp.PSObject.Properties['op'] -or (-not ($rawOp.op -is [string])) -or [string]::IsNullOrWhiteSpace([string]$rawOp.op)) {
                        $failedLockdownRollback.Add(("{0}:<missing-op> (malformed appOps entry)" -f $pkg))
                        Write-Warning ("  [LOCKDOWN REJECTED] Malformed or null appOps entry for '{0}'" -f $pkg)
                        continue
                    }
                    $rawOpName = [string]$rawOp.op
                    if (-not $seenOps.Add($rawOpName)) {
                        $failedLockdownRollback.Add(("{0}:{1} (duplicate appOp)" -f $pkg, $rawOpName))
                        Write-Warning ("  [LOCKDOWN REJECTED] Duplicate appOp '{1}' for '{0}'" -f $pkg, $rawOpName)
                        continue
                    }
                    if ($rawOpName -ceq "COARSE_LOCATION") {
                        $locationOps.Add($rawOp)
                    } else {
                        $nonLocationOps.Add($rawOp)
                    }
                }
                $orderedOps = New-Object System.Collections.Generic.List[object]
                foreach ($o in $nonLocationOps) { $orderedOps.Add($o) }
                foreach ($o in $locationOps) { $orderedOps.Add($o) }
                foreach ($opRec in $orderedOps) {
                    $opName = [string]$opRec.op
                    $opAppliedB = Read-StrictJsonBool -Object $opRec -PropertyName "applied" -DefaultValue $false
                    if (-not $opAppliedB.Valid) {
                        $failedLockdownRollback.Add(("{0}:{1} (non-boolean applied)" -f $pkg, $opName))
                        Write-Warning ("  [LOCKDOWN REJECTED] Non-boolean 'applied' on appOp '{0}:{1}'." -f $pkg, $opName)
                        continue
                    }
                    if (($opName -cnotmatch '^[A-Z0-9_]+\z') -or (-not (Test-DebloatLockdownAppOpAllowed -PackageName $pkg -OpName $opName))) {
                        $failedLockdownRollback.Add(("{0}:{1} (disallowed op)" -f $pkg, $opName))
                        Write-Warning ("  [LOCKDOWN REJECTED] Disallowed AppOp '{1}' for package '{0}'" -f $pkg, $opName)
                        continue
                    }
                    $origMode = if ($null -ne $opRec.PSObject.Properties['originalMode'] -and ($opRec.originalMode -is [string])) { $opRec.originalMode.ToLowerInvariant() } else { "" }
                    $opTarget = if ($null -ne $opRec.PSObject.Properties['targetMode'] -and ($opRec.targetMode -is [string])) { $opRec.targetMode.ToLowerInvariant() } else { "" }
                    $shouldRestoreOp = $opAppliedB.Value -or ($IsIncompleteStatus -and $manifestApplyLockdown -and ($origMode -cne $opTarget))
                    if (-not $shouldRestoreOp) { continue }
                    if ($origMode -cnotin $allowedModes) {
                        $failedLockdownRollback.Add(("{0}:{1} (invalid mode)" -f $pkg, $opName))
                        continue
                    }
                    $opCmd = "cmd appops set {0} {1} {2}" -f $quotedPkg, (Format-PosixSingleQuoted -Value $opName), (Format-PosixSingleQuoted -Value $origMode)
                    $opRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command $opCmd -TimeoutSec 20 -AllowNonZero
                    if (Test-AdbShellMutationSucceeded -Result $opRes) {
                        $restoredLockdown++
                        Write-Host ("  [LOCKDOWN RESTORED] {0}: appops {1} = {2}" -f $pkg, $opName, $origMode) -ForegroundColor Green
                    } else {
                        $failedLockdownRollback.Add(("{0}:{1}" -f $pkg, $opName))
                        Write-Warning ("  [LOCKDOWN FAIL]     {0} appops {1}: {2}" -f $pkg, $opName, $opRes.Combined.Trim())
                    }
                }
            }

            # Restore deviceidle whitelist
            $wlRemovedB = Read-StrictJsonBool -Object $lrec -PropertyName "whitelistRemoved" -DefaultValue $false
            $removeFromWlB = Read-StrictJsonBool -Object $lrec -PropertyName "removeFromDeviceIdleWhitelist" -DefaultValue $false
            $origInWlB = Read-StrictJsonBool -Object $lrec -PropertyName "originalInWhitelist" -DefaultValue $false
            if ((-not $wlRemovedB.Valid) -or (-not $removeFromWlB.Valid) -or (-not $origInWlB.Valid)) {
                $failedLockdownRollback.Add(("{0}:deviceidle (non-boolean whitelist field)" -f $pkg))
                Write-Warning ("  [LOCKDOWN REJECTED] Non-boolean whitelist flag on '{0}'." -f $pkg)
            } else {
                $origWlScope = if ($null -ne $lrec.PSObject.Properties['originalWhitelistScope'] -and ($lrec.originalWhitelistScope -is [string])) { [string]$lrec.originalWhitelistScope } else { "" }
                $shouldRestoreWl = $wlRemovedB.Value -or ($IsIncompleteStatus -and $manifestApplyLockdown -and $removeFromWlB.Value -and $origInWlB.Value -and ($origWlScope -ceq "user"))
                if ($shouldRestoreWl) {
                    if (-not (Test-DebloatLockdownWhitelistRestoreAllowed -PackageName $pkg)) {
                        $failedLockdownRollback.Add(("{0}:deviceidle (whitelist restore disallowed)" -f $pkg))
                        Write-Warning ("  [LOCKDOWN REJECTED] Disallowed deviceidle whitelist restore for '{0}'." -f $pkg)
                    } else {
                        $wlCmd = "dumpsys deviceidle whitelist {0}" -f (Format-PosixSingleQuoted -Value ("+" + $pkg))
                        $wlRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command $wlCmd -TimeoutSec 20 -AllowNonZero
                        if (Test-AdbShellMutationSucceeded -Result $wlRes) {
                            $restoredLockdown++
                            Write-Host ("  [LOCKDOWN RESTORED] {0}: added back to deviceidle whitelist" -f $pkg) -ForegroundColor Green
                        } else {
                            $failedLockdownRollback.Add(("{0}:deviceidle" -f $pkg))
                            Write-Warning ("  [LOCKDOWN FAIL]     {0} deviceidle whitelist restore: {1}" -f $pkg, $wlRes.Combined.Trim())
                        }
                    }
                }
            }

            # Restore standby bucket (BUG-078: enforce bucketShouldChange + Test-StandbyBucketShouldChange, never emit 'never')
            $bktAppliedB = Read-StrictJsonBool -Object $lrec -PropertyName "standbyBucketApplied" -DefaultValue $false
            $bktShouldB = Read-StrictJsonBool -Object $lrec -PropertyName "bucketShouldChange" -DefaultValue $true
            if ((-not $bktAppliedB.Valid) -or (-not $bktShouldB.Valid)) {
                $failedLockdownRollback.Add(("{0}:standby-bucket (non-boolean bucket flag)" -f $pkg))
                Write-Warning ("  [LOCKDOWN REJECTED] Non-boolean standby-bucket flag on '{0}'." -f $pkg)
            } else {
                $origBktRaw = if ($null -ne $lrec.PSObject.Properties['originalStandbyBucket'] -and ($lrec.originalStandbyBucket -is [string])) { $lrec.originalStandbyBucket.Trim().ToLowerInvariant() } else { "" }
                $origBkt = ConvertTo-StandbyBucketName -RawValue $origBktRaw
                $tgtBktRaw = if ($null -ne $lrec.PSObject.Properties['targetStandbyBucket'] -and ($lrec.targetStandbyBucket -is [string])) { $lrec.targetStandbyBucket.Trim().ToLowerInvariant() } else { "" }
                if ([string]::IsNullOrEmpty($tgtBktRaw)) {
                    $catSpec = Get-DebloatBackgroundLockdownSpecForPackage -PackageName $pkg
                    $tgtBktRaw = if ($null -ne $catSpec) { [string]$catSpec.StandbyBucket } else { "rare" }
                }
                $policyAllowsBucketChange = Test-StandbyBucketShouldChange -CurrentBucket $origBkt -TargetBucket $tgtBktRaw
                if ($bktShouldB.Present) {
                    $policyAllowsBucketChange = $policyAllowsBucketChange -and $bktShouldB.Value
                }
                $shouldRestoreBkt = $false
                if ($bktAppliedB.Value) {
                    if ((-not $policyAllowsBucketChange) -or ($origBkt -cnotin $allowedBuckets)) {
                        $failedLockdownRollback.Add(("{0}:standby-bucket (invalid or non-restorable bucket '{1}')" -f $pkg, $origBktRaw))
                        Write-Warning ("  [LOCKDOWN REJECTED] Refusing to restore standby-bucket '{1}' for '{0}'." -f $pkg, $origBktRaw)
                    } else {
                        $shouldRestoreBkt = $true
                    }
                } elseif ($IsIncompleteStatus -and $manifestApplyLockdown -and $policyAllowsBucketChange) {
                    if ($origBkt -cnotin $allowedBuckets) {
                        $failedLockdownRollback.Add(("{0}:standby-bucket (invalid bucket '{1}')" -f $pkg, $origBktRaw))
                    } else {
                        $shouldRestoreBkt = $true
                    }
                }
                if ($shouldRestoreBkt) {
                    $bktCmd = "am set-standby-bucket {0} {1}" -f $quotedPkg, (Format-PosixSingleQuoted -Value $origBkt)
                    $bktRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command $bktCmd -TimeoutSec 20 -AllowNonZero
                    if (Test-AdbShellMutationSucceeded -Result $bktRes) {
                        $restoredLockdown++
                        Write-Host ("  [LOCKDOWN RESTORED] {0}: standby-bucket = {1}" -f $pkg, $origBkt) -ForegroundColor Green
                    } else {
                        $failedLockdownRollback.Add(("{0}:standby-bucket" -f $pkg))
                        Write-Warning ("  [LOCKDOWN FAIL]     {0} standby-bucket restore: {1}" -f $pkg, $bktRes.Combined.Trim())
                    }
                }
            }
        }
    }
    return [PSCustomObject]@{ Count = $restoredLockdown; Failed = $failedLockdownRollback }
}

function Invoke-DebloatRollbackSetting {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$DeviceSerial,
        [Parameter(Mandatory = $true)][object]$Manifest,
        [Parameter(Mandatory = $true)][bool]$IsIncompleteStatus
    )
    $restoredSettings = 0
    $failedSettings = New-Object System.Collections.Generic.List[string]
    $limits = Get-DebloatCatalogLimitMap
    $allowedNamespaces = @("system", "global", "secure")
    $applySettingsBool = Read-StrictJsonBool -Object $Manifest -PropertyName "applySafeSettings" -DefaultValue $false
    if (-not $applySettingsBool.Valid) {
        $failedSettings.Add("applySafeSettings (non-boolean)")
        Write-Warning "  [SETTING REJECTED] Field 'applySafeSettings' in rollback manifest is not a JSON boolean."
    }
    $manifestApplySafeSettings = $applySettingsBool.Valid -and $applySettingsBool.Value
    $hasSettingsChanges = $applySettingsBool.Valid -and ($null -ne $Manifest.PSObject.Properties['settingsChanges']) -and ($null -ne $Manifest.settingsChanges)
    if ($hasSettingsChanges) {
        $rawSettingEntries = @($Manifest.settingsChanges)
        # SEC-027: Enforce catalog entry-count bound before processing settingsChanges
        if ($rawSettingEntries.Count -gt $limits.MaxRollbackSettings) {
            $failedSettings.Add(("settingsChanges (count {0} exceeds catalog max {1})" -f $rawSettingEntries.Count, $limits.MaxRollbackSettings))
            Write-Warning ("  [SETTING REJECTED] settingsChanges contains {0} entries (catalog maximum is {1}); refusing DoS manifest." -f $rawSettingEntries.Count, $limits.MaxRollbackSettings)
            return [PSCustomObject]@{ Count = $restoredSettings; Failed = $failedSettings }
        }
        $seenSettingPairs = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
        foreach ($rec in $rawSettingEntries) {
            if ($null -eq $rec -or (-not ($rec -is [System.Management.Automation.PSCustomObject]))) {
                $failedSettings.Add("<invalid> (non-object setting entry)")
                Write-Warning "  [SETTING REJECTED] Non-object entry in settingsChanges."
                continue
            }
            $nsVal = if ($null -ne $rec.PSObject.Properties['namespace'] -and ($rec.namespace -is [string])) { [string]$rec.namespace } else { "" }
            $keyVal = if ($null -ne $rec.PSObject.Properties['key'] -and ($rec.key -is [string])) { [string]$rec.key } else { "" }
            $pairKey = "{0}/{1}" -f $nsVal, $keyVal
            if (($nsVal -cnotin $allowedNamespaces) -or ($keyVal -notmatch '^[A-Za-z0-9_][A-Za-z0-9_.-]*\z') -or
                (Test-DebloatSettingForbidden -Key $keyVal) -or (-not (Test-DebloatSettingAllowedForRollback -Namespace $nsVal -Key $keyVal))) {
                $failedSettings.Add(("{0} (rejected setting)" -f $pairKey))
                Write-Warning ("  [SETTING REJECTED] Invalid or disallowed setting in rollback manifest: '{0}'" -f $pairKey)
                continue
            }
            if (-not $seenSettingPairs.Add($pairKey)) {
                $failedSettings.Add(("{0} (duplicate setting entry)" -f $pairKey))
                Write-Warning ("  [SETTING REJECTED] Duplicate setting entry '{0}' in rollback manifest." -f $pairKey)
                continue
            }

            $origWasUnsetB = Read-StrictJsonBool -Object $rec -PropertyName "originalWasUnset" -DefaultValue $false
            $recAlreadyB = Read-StrictJsonBool -Object $rec -PropertyName "alreadyMatched" -DefaultValue $false
            $recAppliedB = Read-StrictJsonBool -Object $rec -PropertyName "applied" -DefaultValue $false
            if ((-not $origWasUnsetB.Valid) -or (-not $recAlreadyB.Valid) -or (-not $recAppliedB.Valid)) {
                $failedSettings.Add(("{0} (non-boolean field)" -f $pairKey))
                Write-Warning ("  [SETTING REJECTED] Non-boolean flag on setting '{0}'." -f $pairKey)
                continue
            }

            $origWasUnset = $origWasUnsetB.Value
            $origValProp = $rec.PSObject.Properties['originalValue']
            $origVal = $null
            if ($null -ne $origValProp) { $origVal = $origValProp.Value }
            if ($null -ne $origVal) {
                $isScalarOrig = ($origVal -is [string]) -or ($origVal -is [bool]) -or
                    ($origVal -is [int]) -or ($origVal -is [long]) -or ($origVal -is [double]) -or ($origVal -is [decimal])
                if (-not $isScalarOrig) {
                    $failedSettings.Add(("{0} (non-scalar originalValue)" -f $pairKey))
                    Write-Warning ("  [SETTING REJECTED] Non-scalar originalValue for '{0}'." -f $pairKey)
                    continue
                }
            }

            $targetVal = if ($null -ne $rec.PSObject.Properties['targetValue'] -and ($rec.targetValue -is [string])) { [string]$rec.targetValue } else { "" }
            $recAlreadyMatched = $recAlreadyB.Value
            if (-not $recAlreadyMatched) {
                $recAlreadyMatched = Test-SettingMatchesTarget -OriginalValue $origVal -OriginalWasUnset $origWasUnset -TargetValue $targetVal
            }

            $shouldRestore = $recAppliedB.Value -or ($IsIncompleteStatus -and $manifestApplySafeSettings -and (-not $recAlreadyMatched))
            if (-not $shouldRestore) { continue }

            if ($origWasUnset -or $null -eq $origVal -or (($origVal -is [string]) -and ($origVal -ceq "null"))) {
                $cmd = Format-AndroidSettingDeleteCommand -Namespace $nsVal -Key $keyVal
                $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command $cmd -TimeoutSec 20 -AllowNonZero
                if (Test-AdbShellMutationSucceeded -Result $res) {
                    $restoredSettings++
                    Write-Host ("  [SETTING DELETED]  {0}/{1} (restored unset state)" -f $nsVal, $keyVal) -ForegroundColor Green
                } else {
                    $failedSettings.Add(("{0}/{1}" -f $nsVal, $keyVal))
                    Write-Warning ("  [SETTING FAIL]     {0}/{1} (exit={2}): {3}" -f $nsVal, $keyVal, $res.ExitCode, $res.Combined.Trim())
                }
            } else {
                $origValStr = if ($origVal -is [bool]) {
                    if ($origVal) { "true" } else { "false" }
                } elseif ($origVal -is [string]) {
                    $origVal
                } else {
                    [System.Convert]::ToString($origVal, [System.Globalization.CultureInfo]::InvariantCulture)
                }
                if (-not (Test-SafeRollbackSettingValue -Namespace $nsVal -Key $keyVal -Value $origValStr)) {
                    $failedSettings.Add(("{0} (disallowed originalValue '{1}')" -f $pairKey, $origValStr))
                    Write-Warning ("  [SETTING REJECTED] Disallowed originalValue '{1}' for '{0}'" -f $pairKey, $origValStr)
                    continue
                }
                $cmd = Format-AndroidSettingPutCommand -Namespace $nsVal -Key $keyVal -Value $origValStr
                $res = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command $cmd -TimeoutSec 20 -AllowNonZero
                if (Test-AdbShellMutationSucceeded -Result $res) {
                    $restoredSettings++
                    Write-Host ("  [SETTING RESTORED] {0}/{1} = '{2}'" -f $nsVal, $keyVal, $origValStr) -ForegroundColor Green
                } else {
                    $failedSettings.Add(("{0}/{1}" -f $nsVal, $keyVal))
                    Write-Warning ("  [SETTING FAIL]     {0}/{1} (exit={2}): {3}" -f $nsVal, $keyVal, $res.ExitCode, $res.Combined.Trim())
                }
            }
        }
    }
    return [PSCustomObject]@{ Count = $restoredSettings; Failed = $failedSettings }
}

function Invoke-DebloatRollbackPackage {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$DeviceSerial,
        [AllowEmptyCollection()][string[]]$PackagesToEnable = @()
    )
    $reEnabledCount = 0
    $reEnabledPkgs = New-Object System.Collections.Generic.List[string]
    $failedEnables = New-Object System.Collections.Generic.List[string]
    foreach ($pkg in $PackagesToEnable) {
        if ([string]::IsNullOrWhiteSpace($pkg)) { continue }
        if (Test-DebloatBaselinePreDisabledStub -PackageName $pkg) {
            $failedEnables.Add(("{0} (rejected baseline stub)" -f $pkg))
            Write-Warning ("  [SKIP BASELINE STUB] Refusing to touch pre-disabled baseline stub: {0}" -f $pkg)
            continue
        }
        if (-not (Test-DebloatPackageAllowlisted -PackageName $pkg)) {
            $failedEnables.Add(("{0} (rejected non-allowlist)" -f $pkg))
            Write-Warning ("  [SKIP NON-ALLOWLIST] Manifest entry '{0}' is outside Category A allowlist; skipping." -f $pkg)
            continue
        }
        $enRes = Invoke-AdbShell -AdbPath $AdbPath -Serial $DeviceSerial -Command ("pm enable --user 0 {0}" -f (Format-PosixSingleQuoted -Value $pkg)) -TimeoutSec 30 -AllowNonZero
        if ($enRes.ExitCode -eq 0 -and ($enRes.Combined -match 'new state:\s*enabled')) {
            $reEnabledCount++
            $reEnabledPkgs.Add($pkg)
            Write-Host ("  [ENABLED] {0}" -f $pkg) -ForegroundColor Green
        } else {
            $failedEnables.Add($pkg)
            Write-Warning ("  [FAILED]  {0} (exit={1}): {2}" -f $pkg, $enRes.ExitCode, $enRes.Combined.Trim())
        }
    }

    $stillNotEnabled = New-Object System.Collections.Generic.List[string]
    if ($reEnabledPkgs.Count -gt 0) {
        $enabledAfter = Get-DevicePackageList -AdbPath $AdbPath -Serial $DeviceSerial -Filter "enabled"
        $enabledAfterSet = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
        foreach ($p in $enabledAfter) { [void]$enabledAfterSet.Add($p) }
        foreach ($p in $reEnabledPkgs) {
            if (-not $enabledAfterSet.Contains($p)) {
                $stillNotEnabled.Add($p)
            }
        }
        if ($stillNotEnabled.Count -gt 0) {
            Write-Warning ("  [VERIFY] Not shown in pm list packages -e: {0}" -f ($stillNotEnabled -join ", "))
        } elseif ($failedEnables.Count -eq 0) {
            Write-Host "  [VERIFY] Live enabled check: PASS (all re-enabled packages confirmed)" -ForegroundColor Green
        }
    }
    return [PSCustomObject]@{
        Count           = $reEnabledCount
        Failed          = $failedEnables
        StillNotEnabled = $stillNotEnabled
    }
}

function Invoke-DebloatRollback {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$DeviceSerial,
        [Parameter(Mandatory = $true)][string]$BackupsRoot,
        [Parameter(Mandatory = $true)][string]$BenchDir,
        [AllowEmptyString()][string]$RollbackFile = "",
        [string]$FileNamePattern = '^debloat-rollback-\d{8}-\d{6}(?:_\d{2,})?\.json\z'
    )
    # BUG-143: Normalize DeviceSerial consistently at entry so auto-selection and serial guard always match
    $targetSerial = $DeviceSerial.Trim()
    if ([string]::IsNullOrWhiteSpace($targetSerial)) {
        throw "SAFETY BLOCK: DeviceSerial cannot be empty during rollback."
    }

    $maxManifestBytes = 2 * 1024 * 1024
    $resolvedManifest = ""
    $autoSelectedCandidates = @()
    if (-not [string]::IsNullOrWhiteSpace($RollbackFile)) {
        $resolvedManifest = Resolve-BenchFilePath -InputPath $RollbackFile -BenchDir $BenchDir
        if (-not (Test-Path -LiteralPath $resolvedManifest -PathType Leaf)) {
            throw "Rollback manifest file not found: $resolvedManifest"
        }
    } else {
        $safeBackupsRoot = Assert-SafeLocalFilePath -Path $BackupsRoot
        if (-not (Test-Path -LiteralPath $safeBackupsRoot -PathType Container)) {
            throw "No backups directory found at '$BackupsRoot'. Pass -RollbackFile explicitly."
        }
        $allCandidates = @(Get-DebloatRollbackManifestCandidate -BackupsRoot $safeBackupsRoot -FileNamePattern $FileNamePattern)
        if ($allCandidates.Count -eq 0) {
            throw "No debloat-rollback-*.json manifests found in '$BackupsRoot'."
        }
        $deviceCandidates = New-Object System.Collections.Generic.List[object]
        foreach ($cand in $allCandidates) {
            try {
                [void](Assert-SafeLocalFilePath -Path $cand.FullName)
                if ($cand.Length -gt $maxManifestBytes) { continue }
                $candRaw = Get-Content -LiteralPath $cand.FullName -Raw -Encoding UTF8 -ErrorAction Stop
                if ([string]::IsNullOrWhiteSpace($candRaw)) { continue }
                $candObj = $candRaw | ConvertFrom-Json
                if ($null -ne $candObj -and ($candObj -is [System.Management.Automation.PSCustomObject]) -and
                    $null -ne $candObj.PSObject.Properties['serial'] -and ($candObj.serial -is [string]) -and
                    $candObj.serial.Trim() -ceq $targetSerial) {
                    $deviceCandidates.Add($cand)
                }
            } catch {
                Write-Verbose ("Skipping unreadable or unsafe rollback candidate '{0}': {1}" -f $cand.FullName, $_.Exception.Message)
            }
        }
        if ($deviceCandidates.Count -eq 0) {
            throw ("No debloat-rollback-*.json manifests found for device '{0}' in '{1}' (checked {2} manifest(s)). Pass -RollbackFile explicitly if needed." -f $targetSerial, $BackupsRoot, $allCandidates.Count)
        }
        $autoSelectedCandidates = @($deviceCandidates.ToArray())
        $resolvedManifest = Assert-SafeLocalFilePath -Path $autoSelectedCandidates[0].FullName
    }

    if ((Get-Item -LiteralPath $resolvedManifest).Length -gt $maxManifestBytes) {
        throw ("SAFETY BLOCK: Rollback manifest '{0}' exceeds maximum allowed size (2 MiB)." -f $resolvedManifest)
    }

    Write-Host "[ROLLBACK] Loading manifest: $resolvedManifest" -ForegroundColor Cyan
    $rawJson = Get-Content -LiteralPath $resolvedManifest -Raw -Encoding UTF8
    if ([string]::IsNullOrWhiteSpace($rawJson)) {
        throw "Rollback manifest file is empty: $resolvedManifest"
    }
    $manifest = $rawJson | ConvertFrom-Json
    if ($null -eq $manifest -or (-not ($manifest -is [System.Management.Automation.PSCustomObject]))) {
        throw "Rollback manifest must contain a JSON object: $resolvedManifest"
    }

    # Validate rollback schema version (strict integer 1 or 2) and presence of at least one rollback schema key
    $schemaVerProp = $manifest.PSObject.Properties['schemaVersion']
    $schemaVerVal = $null
    if ($null -ne $schemaVerProp) { $schemaVerVal = $schemaVerProp.Value }
    $validSchemaVer = ($null -ne $schemaVerVal) -and
        (($schemaVerVal -is [int]) -or ($schemaVerVal -is [long])) -and
        (([long]$schemaVerVal -eq 1L) -or ([long]$schemaVerVal -eq 2L))
    $rollbackSchemaKeys = @("packagesDisabledByScript", "packagesPlannedToDisable", "settingsChanges", "backgroundLockdownChanges", "imeChange", "dailyAppsCompiled", "dailyAppsPlannedToOptimize")
    $hasRollbackKey = $false
    foreach ($rk in $rollbackSchemaKeys) {
        if ($null -ne $manifest.PSObject.Properties[$rk]) {
            $hasRollbackKey = $true
            break
        }
    }
    if ((-not $validSchemaVer) -or (-not $hasRollbackKey)) {
        throw ("SAFETY BLOCK: File '{0}' is not a valid debloat rollback manifest (schemaVersion='{1}', rollbackKeysFound={2})." -f $resolvedManifest, $schemaVerVal, $hasRollbackKey)
    }

    # Verify target serial matches manifest serial strictly (string + case-sensitive)
    $manifestSerialProp = $manifest.PSObject.Properties['serial']
    $manifestSerialRaw = $null
    if ($null -ne $manifestSerialProp) { $manifestSerialRaw = $manifestSerialProp.Value }
    $manifestSerial = if ($manifestSerialRaw -is [string]) { $manifestSerialRaw.Trim() } else { "" }
    if ([string]::IsNullOrWhiteSpace($manifestSerial) -or ($manifestSerial -cne $targetSerial)) {
        throw ("SAFETY BLOCK: Rollback manifest serial '{0}' does not match connected device '{1}'. Refusing cross-device or unverified rollback." -f $manifestSerial, $targetSerial)
    }

    # BUG-143: Strictly validate manifest status (reject non-string, missing, or unknown values)
    $validStatuses = @("completed", "in_progress", "completed_with_errors")
    $statusProp = $manifest.PSObject.Properties['status']
    if ($null -eq $statusProp -or (-not ($statusProp.Value -is [string])) -or ($validStatuses -cnotcontains [string]$statusProp.Value)) {
        $badStatusDisp = if ($null -eq $statusProp) { "<missing>" } else { [string]$statusProp.Value }
        throw ("SAFETY BLOCK: Rollback manifest '{0}' has invalid or unsupported status '{1}' (expected one of: completed, in_progress, completed_with_errors)." -f $resolvedManifest, $badStatusDisp)
    }
    $manifestStatus = [string]$statusProp.Value
    $isIncompleteStatus = ($manifestStatus -ceq "in_progress" -or $manifestStatus -ceq "completed_with_errors")

    $limits = Get-DebloatCatalogLimitMap
    $rawDisabled = @(if ($null -ne $manifest.PSObject.Properties['packagesDisabledByScript'] -and $null -ne $manifest.packagesDisabledByScript) { $manifest.packagesDisabledByScript })
    $rawPlanned = @(if ($isIncompleteStatus -and $null -ne $manifest.PSObject.Properties['packagesPlannedToDisable'] -and $null -ne $manifest.packagesPlannedToDisable) { $manifest.packagesPlannedToDisable })
    if ($rawDisabled.Count -gt $limits.MaxAllowlistPackages -or $rawPlanned.Count -gt $limits.MaxAllowlistPackages) {
        throw ("SAFETY BLOCK: Rollback manifest package list exceeds Category A catalog maximum ({0})." -f $limits.MaxAllowlistPackages)
    }

    $pkgUnionList = New-Object System.Collections.Generic.List[string]
    $pkgUnionSeen = New-Object 'System.Collections.Generic.HashSet[string]' ([System.StringComparer]::Ordinal)
    foreach ($item in $rawDisabled) {
        if ($null -ne $item -and $pkgUnionSeen.Add([string]$item)) { $pkgUnionList.Add([string]$item) }
    }
    if ($isIncompleteStatus) {
        Write-Warning ("[ROLLBACK] Manifest status is '{0}'; restoring recorded and planned mutations to guarantee clean recovery." -f $manifestStatus)
        foreach ($item in $rawPlanned) {
            if ($null -ne $item -and $pkgUnionSeen.Add([string]$item)) { $pkgUnionList.Add([string]$item) }
        }
    }
    $packagesToEnable = @($pkgUnionList.ToArray())

    if ($autoSelectedCandidates.Count -gt 1 -and $packagesToEnable.Count -eq 0) {
        $earlierPkgManifests = @(Find-PriorPackageRollbackManifest -ManifestFiles ($autoSelectedCandidates | Select-Object -Skip 1))
        if ($earlierPkgManifests.Count -gt 0) {
            Write-Warning "Auto-selected latest manifest has 0 disabled packages, while an earlier manifest recorded disabled packages."
            Write-Host ("  Earlier rollback manifest : {0}" -f $earlierPkgManifests[0]) -ForegroundColor Yellow
            Write-Host ("  Rollback earlier packages : powershell -ExecutionPolicy Bypass -File .\tools\bench\03-debloat.ps1 -Mode Rollback -RollbackFile {0}" -f (Format-PsSingleQuoted -Value $earlierPkgManifests[0])) -ForegroundColor Yellow
            if ($earlierPkgManifests.Count -gt 1) {
                foreach ($extraPath in ($earlierPkgManifests | Select-Object -Skip 1)) {
                    Write-Host ("  Additional earlier manifest: {0}" -f $extraPath) -ForegroundColor Yellow
                }
            }
        }
    }

    # BUG-074 safe dependency order: 5 (dexopt) -> 1 (packages + verify) -> 4 (IME) -> 3 (lockdown) -> 2 (settings)
    # Re-enabling disabled packages BEFORE IME restoration ensures Category A IME services (e.g. Google Voice Typing)
    # are registered in IMMS before originalEnabledImes / default_input_method are validated and restored.
    $dexRes = Invoke-DebloatRollbackDexopt -AdbPath $AdbPath -DeviceSerial $targetSerial -Manifest $manifest -IsIncompleteStatus $isIncompleteStatus
    $pkgRes = Invoke-DebloatRollbackPackage -AdbPath $AdbPath -DeviceSerial $targetSerial -PackagesToEnable $packagesToEnable
    $imeRes = Invoke-DebloatRollbackIme -AdbPath $AdbPath -DeviceSerial $targetSerial -Manifest $manifest -IsIncompleteStatus $isIncompleteStatus
    $ldRes = Invoke-DebloatRollbackLockdown -AdbPath $AdbPath -DeviceSerial $targetSerial -Manifest $manifest -IsIncompleteStatus $isIncompleteStatus
    $setRes = Invoke-DebloatRollbackSetting -AdbPath $AdbPath -DeviceSerial $targetSerial -Manifest $manifest -IsIncompleteStatus $isIncompleteStatus

    $rollbackHasErrors = ($pkgRes.Failed.Count -gt 0) -or ($pkgRes.StillNotEnabled.Count -gt 0) -or ($setRes.Failed.Count -gt 0) -or ($ldRes.Failed.Count -gt 0) -or ($imeRes.Failed.Count -gt 0) -or ($dexRes.Failed.Count -gt 0)
    if ($rollbackHasErrors) {
        Write-Host ""
        Write-Host "================================================================" -ForegroundColor Red
        Write-Host ("  ROLLBACK FINISHED WITH ERRORS: {0} pkgs, {1} settings, {2} lockdown, {3} ime, {4} dexopt reset." -f `
            $pkgRes.Count, $setRes.Count, $ldRes.Count, $imeRes.Count, $dexRes.Count) -ForegroundColor Red
        if ($pkgRes.Failed.Count -gt 0) {
            Write-Host ("  Failed pm enable ({0})          : {1}" -f $pkgRes.Failed.Count, ($pkgRes.Failed -join ", ")) -ForegroundColor Red
        }
        if ($pkgRes.StillNotEnabled.Count -gt 0) {
            Write-Host ("  Live verify missing ({0})       : {1}" -f $pkgRes.StillNotEnabled.Count, ($pkgRes.StillNotEnabled -join ", ")) -ForegroundColor Red
        }
        if ($setRes.Failed.Count -gt 0) {
            Write-Host ("  Failed/rejected settings ({0})  : {1}" -f $setRes.Failed.Count, ($setRes.Failed -join ", ")) -ForegroundColor Red
        }
        if ($ldRes.Failed.Count -gt 0) {
            Write-Host ("  Failed lockdown restores ({0})  : {1}" -f $ldRes.Failed.Count, ($ldRes.Failed -join ", ")) -ForegroundColor Red
        }
        if ($imeRes.Failed.Count -gt 0) {
            Write-Host ("  Failed IME restores ({0})       : {1}" -f $imeRes.Failed.Count, ($imeRes.Failed -join ", ")) -ForegroundColor Red
        }
        if ($dexRes.Failed.Count -gt 0) {
            Write-Host ("  Failed dexopt resets ({0})      : {1}" -f $dexRes.Failed.Count, ($dexRes.Failed -join ", ")) -ForegroundColor Red
        }
        Write-Host "================================================================" -ForegroundColor Red
        return $false
    }

    Write-Host ""
    Write-Host "================================================================" -ForegroundColor Green
    Write-Host ("  ROLLBACK COMPLETE: {0} pkgs, {1} settings, {2} lockdown, {3} ime, {4} dexopt reset." -f `
        $pkgRes.Count, $setRes.Count, $ldRes.Count, $imeRes.Count, $dexRes.Count) -ForegroundColor Green
    Write-Host "  (4 pre-disabled baseline stubs were never touched.)" -ForegroundColor Green
    Write-Host "================================================================" -ForegroundColor Green
    return $true
}
