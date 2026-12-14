<#
.SYNOPSIS
    Shared authoritative NotificationListenerService live-binding parser for AOSP Android 9 Pie
    ('Live notification listeners (N):' + IBinder proxy) and newer ManagedServiceInfo formats,
    used by both 02-install-and-smoke.ps1 and 04-diag-and-hotfix.ps1 (PROTO-017, BUG-072, BUG-084).
#>

function Test-DriveDeckNotificationListenerBound {
    param(
        [AllowEmptyCollection()][AllowNull()][string[]]$Lines
    )
    if ($null -eq $Lines -or $Lines.Count -eq 0) {
        return $false
    }
    $compPattern = 'tools\.hulauncher/(?:tools\.hulauncher\.|\.)service\.MediaNotificationListener'
    $inLiveSection = $false
    $inExcludedSection = $false

    foreach ($raw in $Lines) {
        if ($null -eq $raw) { continue }
        $ln = $raw.Trim()
        if ([string]::IsNullOrEmpty($ln)) { continue }

        # AOSP Android 9 Pie ManagedServices.dump(): "Live notification listeners (N):"
        # and newer AOSP variants: "Live listeners (N):"
        if ($ln -match '(?i)^Live\s+(?:notification\s+)?listeners\s*\((\d+)\)\s*:?') {
            $liveCount = [int]$Matches[1]
            $inLiveSection = ($liveCount -gt 0)
            $inExcludedSection = ($liveCount -le 0)
            continue
        }
        if ($ln -match '(?i)^Notification\s+listeners\s*\(0\s+live\)') {
            $inLiveSection = $false
            $inExcludedSection = $true
            continue
        }
        if ($ln -match '(?i)^(?:All\s+(?:notification\s+)?listeners|Enabled\s+(?:notification\s+)?listeners|Condition\s+providers|Notification\s+assistants|Snoozed|Disallowed|Zen\s+Mode|RankingHelper|Allowed\s+listeners)\b') {
            $inLiveSection = $false
            $inExcludedSection = $true
            continue
        }
        # Any unindented new top-level section header terminates the Live section
        if (($raw -match '^\S') -and ($ln -notmatch 'ComponentInfo\{')) {
            $inLiveSection = $false
            $inExcludedSection = $false
        }

        if ($ln -notmatch $compPattern) { continue }
        if ($ln -match '(?i)\b(?:connection=null|service=null|not\s+bound|unbound|disabled|disallowed)\b') {
            continue
        }
        if ($ln -match '(?i)^enabled(?:_notification_listeners)?\s*=') {
            continue
        }
        # Reject AOSP Pie null IBinder entries: "ComponentInfo{...} (user 0): null"
        if ($ln -match '(?i)\)\s*:\s*(?:null|<null>|none|\s*)\z') {
            continue
        }

        if ((-not $inExcludedSection) -and ($ln -match ('(?i)ManagedServiceInfo\[.*ComponentInfo\{' + $compPattern + '\}'))) {
            return $true
        }
        if ($inLiveSection) {
            if ($ln -match ('(?i)ComponentInfo\{' + $compPattern + '\}\s*\([^)]*\)\s*:\s*\S+')) {
                return $true
            }
            if ($ln -match ('(?i)ComponentInfo\{' + $compPattern + '\}') -and ($ln -match '(?i)\b(?:connection=|service=)')) {
                return $true
            }
        }
    }
    return $false
}
