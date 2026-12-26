<#
.SYNOPSIS
    Win32 Job Object process-tree lifecycle, atomic file I/O, and ADB execution/socket
    safety guards (ARCH-002 Layer 1, depends only on Layer 0 BenchPrimitives.ps1).
#>

if (-not (Get-Command Assert-SafeLocalFilePath -ErrorAction SilentlyContinue)) {
    $script:AdbPrimitivesPath = Join-Path $PSScriptRoot "BenchPrimitives.ps1"
    if (Test-Path -LiteralPath $script:AdbPrimitivesPath -PathType Leaf) {
        . $script:AdbPrimitivesPath
    }
}

if (-not ('DriveDeck.Win32BenchNative' -as [type])) {
    Add-Type -Language CSharp -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Runtime.InteropServices;

namespace DriveDeck
{
    public static class Win32BenchNative
    {
        private const uint ERROR_ALREADY_EXISTS = 183;
        private const uint MOVEFILE_REPLACE_EXISTING = 0x00000001;
        private const uint MOVEFILE_WRITE_THROUGH = 0x00000008;
        private const uint JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x00002000;
        private const int JobObjectExtendedLimitInformation = 9;
        private const uint TH32CS_SNAPPROCESS = 0x00000002;
        private const uint PROCESS_TERMINATE = 0x0001;
        private const uint PROCESS_QUERY_LIMITED_INFORMATION = 0x1000;

        [StructLayout(LayoutKind.Sequential)]
        private struct JOBOBJECT_BASIC_LIMIT_INFORMATION
        {
            public long PerProcessUserTimeLimit;
            public long PerJobUserTimeLimit;
            public uint LimitFlags;
            public UIntPtr MinimumWorkingSetSize;
            public UIntPtr MaximumWorkingSetSize;
            public uint ActiveProcessLimit;
            public UIntPtr Affinity;
            public uint PriorityClass;
            public uint SchedulingClass;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct IO_COUNTERS
        {
            public ulong ReadOperationCount;
            public ulong WriteOperationCount;
            public ulong OtherOperationCount;
            public ulong ReadTransferCount;
            public ulong WriteTransferCount;
            public ulong OtherTransferCount;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct JOBOBJECT_EXTENDED_LIMIT_INFORMATION
        {
            public JOBOBJECT_BASIC_LIMIT_INFORMATION BasicLimitInformation;
            public IO_COUNTERS IoInfo;
            public UIntPtr ProcessMemoryLimit;
            public UIntPtr JobMemoryLimit;
            public UIntPtr PeakProcessMemoryUsed;
            public UIntPtr PeakJobMemoryUsed;
        }

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        private struct PROCESSENTRY32W
        {
            public uint dwSize;
            public uint cntUsage;
            public uint th32ProcessID;
            public IntPtr th32DefaultHeapID;
            public uint th32ModuleID;
            public uint cntThreads;
            public uint th32ParentProcessID;
            public int pcPriClassBase;
            public uint dwFlags;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 260)]
            public string szExeFile;
        }

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern bool CreateDirectoryW(string lpPathName, IntPtr lpSecurityAttributes);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern bool MoveFileExW(string lpExistingFileName, string lpNewFileName, uint dwFlags);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr CreateJobObjectW(IntPtr lpJobAttributes, string lpName);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool SetInformationJobObject(
            IntPtr hJob,
            int JobObjectInfoClass,
            IntPtr lpJobObjectInfo,
            uint cbJobObjectInfoLength);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool AssignProcessToJobObject(IntPtr hJob, IntPtr hProcess);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool TerminateJobObject(IntPtr hJob, uint uExitCode);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool CloseHandle(IntPtr hObject);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr CreateToolhelp32Snapshot(uint dwFlags, uint th32ProcessID);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern bool Process32FirstW(IntPtr hSnapshot, ref PROCESSENTRY32W lppe);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern bool Process32NextW(IntPtr hSnapshot, ref PROCESSENTRY32W lppe);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr OpenProcess(uint dwDesiredAccess, bool bInheritHandle, uint dwProcessId);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool TerminateProcess(IntPtr hProcess, uint uExitCode);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool GetProcessTimes(
            IntPtr hProcess,
            out long lpCreationTime,
            out long lpExitTime,
            out long lpKernelTime,
            out long lpUserTime);

        public static bool TryCreateDirectoryExclusive(string path)
        {
            if (CreateDirectoryW(path, IntPtr.Zero))
            {
                return true;
            }
            int err = Marshal.GetLastWin32Error();
            if (err == (int)ERROR_ALREADY_EXISTS)
            {
                return false;
            }
            throw new Win32Exception(err, "CreateDirectoryW failed for '" + path + "' (error " + err + ").");
        }

        public static void MoveFileAtomicReplace(string sourcePath, string destPath)
        {
            if (MoveFileExW(sourcePath, destPath, MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH))
            {
                return;
            }
            int err = Marshal.GetLastWin32Error();
            if (err == 5)
            {
                throw new UnauthorizedAccessException("MoveFileExW access denied replacing '" + destPath + "' (Win32 error 5).");
            }
            throw new System.IO.IOException("MoveFileExW failed replacing '" + destPath + "' (Win32 error " + err + ").", unchecked((int)(0x80070000u | (uint)err)));
        }

        public static IntPtr CreateKillOnCloseJob()
        {
            IntPtr job = CreateJobObjectW(IntPtr.Zero, null);
            if (job == IntPtr.Zero)
            {
                return IntPtr.Zero;
            }
            var info = new JOBOBJECT_EXTENDED_LIMIT_INFORMATION();
            info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            int len = Marshal.SizeOf(typeof(JOBOBJECT_EXTENDED_LIMIT_INFORMATION));
            IntPtr ptr = Marshal.AllocHGlobal(len);
            try
            {
                Marshal.StructureToPtr(info, ptr, false);
                if (!SetInformationJobObject(job, JobObjectExtendedLimitInformation, ptr, (uint)len))
                {
                    CloseHandle(job);
                    return IntPtr.Zero;
                }
            }
            finally
            {
                Marshal.FreeHGlobal(ptr);
            }
            return job;
        }

        public static bool AssignProcess(IntPtr jobHandle, IntPtr processHandle)
        {
            if (jobHandle == IntPtr.Zero || processHandle == IntPtr.Zero)
            {
                return false;
            }
            return AssignProcessToJobObject(jobHandle, processHandle);
        }

        public static void TerminateAndCloseJob(IntPtr jobHandle)
        {
            if (jobHandle == IntPtr.Zero)
            {
                return;
            }
            try
            {
                TerminateJobObject(jobHandle, 1);
            }
            finally
            {
                CloseHandle(jobHandle);
            }
        }

        public static void CloseJob(IntPtr jobHandle)
        {
            if (jobHandle != IntPtr.Zero)
            {
                CloseHandle(jobHandle);
            }
        }

        public static void DetachAndCloseJob(IntPtr jobHandle)
        {
            if (jobHandle == IntPtr.Zero)
            {
                return;
            }
            int len = Marshal.SizeOf(typeof(JOBOBJECT_EXTENDED_LIMIT_INFORMATION));
            IntPtr ptr = Marshal.AllocHGlobal(len);
            try
            {
                var info = new JOBOBJECT_EXTENDED_LIMIT_INFORMATION();
                info.BasicLimitInformation.LimitFlags = 0;
                Marshal.StructureToPtr(info, ptr, false);
                SetInformationJobObject(jobHandle, JobObjectExtendedLimitInformation, ptr, (uint)len);
            }
            finally
            {
                Marshal.FreeHGlobal(ptr);
                CloseHandle(jobHandle);
            }
        }

        public static long GetProcessCreationFileTimeUtc(IntPtr processHandle)
        {
            if (processHandle == IntPtr.Zero) return 0;
            long c, e, k, u;
            if (GetProcessTimes(processHandle, out c, out e, out k, out u))
            {
                return c;
            }
            return 0;
        }

        public static void KillProcessTreeVerified(int rootPid, long rootCreationFileTime)
        {
            if (rootPid <= 0) return;
            IntPtr snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
            if (snap == IntPtr.Zero || snap == new IntPtr(-1)) return;
            var childrenByParent = new Dictionary<uint, List<uint>>();
            try
            {
                var entry = new PROCESSENTRY32W();
                entry.dwSize = (uint)Marshal.SizeOf(typeof(PROCESSENTRY32W));
                if (Process32FirstW(snap, ref entry))
                {
                    do
                    {
                        List<uint> list;
                        if (!childrenByParent.TryGetValue(entry.th32ParentProcessID, out list))
                        {
                            list = new List<uint>();
                            childrenByParent[entry.th32ParentProcessID] = list;
                        }
                        list.Add(entry.th32ProcessID);
                    } while (Process32NextW(snap, ref entry));
                }
            }
            finally
            {
                CloseHandle(snap);
            }

            var ordered = new List<uint>();
            var visited = new HashSet<uint>();
            var queue = new Queue<uint>();
            uint uRoot = (uint)rootPid;
            visited.Add(uRoot);
            queue.Enqueue(uRoot);
            while (queue.Count > 0)
            {
                uint cur = queue.Dequeue();
                ordered.Add(cur);
                List<uint> kids;
                if (childrenByParent.TryGetValue(cur, out kids))
                {
                    for (int i = 0; i < kids.Count; i++)
                    {
                        if (visited.Add(kids[i]))
                        {
                            queue.Enqueue(kids[i]);
                        }
                    }
                }
            }

            for (int i = ordered.Count - 1; i >= 0; i--)
            {
                uint pid = ordered[i];
                IntPtr hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION | PROCESS_TERMINATE, false, pid);
                if (hProc == IntPtr.Zero) continue;
                try
                {
                    long c, e, k, u;
                    if (rootCreationFileTime > 0 && GetProcessTimes(hProc, out c, out e, out k, out u))
                    {
                        if (c < rootCreationFileTime)
                        {
                            continue;
                        }
                    }
                    TerminateProcess(hProc, 1);
                }
                finally
                {
                    CloseHandle(hProc);
                }
            }
        }
    }
}
'@
}

function Assert-SafeAdbExecutablePath {
    param(
        [AllowEmptyString()][AllowNull()][string]$AdbPath
    )
    if ([string]::IsNullOrWhiteSpace($AdbPath) -or ($AdbPath -match '[\x00-\x1F\x7F]')) {
        throw "HARD SAFETY BLOCK: AdbPath is empty or contains control characters."
    }
    if ($AdbPath.IndexOf('"') -ge 0 -or $AdbPath.IndexOf("'") -ge 0) {
        throw ("HARD SAFETY BLOCK: Refusing AdbPath '{0}' containing single or double quotes (cmd.exe / argument injection guard)." -f $AdbPath)
    }
    $trimmed = $AdbPath.Trim()
    $strippedTail = $trimmed -replace '[\s.]+$', ''
    if ([string]::IsNullOrWhiteSpace($strippedTail)) {
        throw ("HARD SAFETY BLOCK: AdbPath '{0}' is empty after stripping trailing whitespace/dots." -f $AdbPath)
    }

    $blockedExtPattern = '(?i)\.(?:bat|cmd|com|ps1|psd1|psm1|vbs|vbe|js|jse|wsf|wsh|hta|msc|pif|scr|cpl|lnk|reg|inf|msi|msp|jar|py|sh)\z'
    if ($strippedTail -match $blockedExtPattern) {
        throw ("HARD SAFETY BLOCK: Refusing to invoke script/batch shim '{0}' via Invoke-Adb (cmd.exe injection guard)." -f $AdbPath)
    }

    try {
        $resolved = Assert-SafeLocalFilePath -Path $trimmed
    } catch {
        throw ("HARD SAFETY BLOCK: Unsafe AdbPath '{0}': {1}" -f $AdbPath, $_.Exception.Message)
    }

    $resolvedStripped = $resolved -replace '[\s.]+$', ''
    if ($resolvedStripped -match $blockedExtPattern) {
        throw ("HARD SAFETY BLOCK: Refusing resolved script/batch shim '{0}' via Invoke-Adb." -f $resolved)
    }

    $ext = [System.IO.Path]::GetExtension($resolvedStripped)
    if (-not [string]::IsNullOrEmpty($ext) -and ($ext -ine ".exe")) {
        throw ("HARD SAFETY BLOCK: Refusing non-.exe AdbPath '{0}' (extension '{1}')." -f $AdbPath, $ext)
    }
    if (($trimmed -notmatch '[\\/ :]') -and (-not (Test-Path -LiteralPath $resolved -PathType Leaf))) {
        return $trimmed
    }
    return $resolved
}

function Assert-SafeAdbServerSocket {
    $rawSocket = $env:ADB_SERVER_SOCKET
    if ([string]::IsNullOrWhiteSpace($rawSocket)) {
        return
    }
    $sock = $rawSocket.Trim()
    if ($sock -match '[\x00-\x1F\x7F\s"'']') {
        throw ("HARD SAFETY BLOCK: ADB_SERVER_SOCKET '{0}' contains whitespace, quotes, or control characters." -f $rawSocket)
    }
    if (Test-ForbiddenAdbSerial -CandidateSerial $sock) {
        throw ("HARD SAFETY BLOCK: Refusing to invoke ADB while ADB_SERVER_SOCKET targets forbidden host '{0}'." -f $sock)
    }
    if ($sock -match '^(?i)(?:tcp|tls):(.*)$') {
        $rest = $Matches[1]
        if ([string]::IsNullOrWhiteSpace($rest)) {
            throw ("HARD SAFETY BLOCK: Malformed ADB_SERVER_SOCKET '{0}'." -f $sock)
        }
        if ($rest -match '^\d+\z') {
            return
        }
        $hostPart = $rest
        if ($rest -match '^\[([^\]]+)\](?::\d+)?\z') {
            $hostPart = $Matches[1]
        } elseif ($rest -match '^([^:]+):\d+\z') {
            $hostPart = $Matches[1]
        }
        if (Test-ForbiddenAdbSerial -CandidateSerial $hostPart) {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB while ADB_SERVER_SOCKET host '{0}' is forbidden." -f $hostPart)
        }
        $isLoopback = ($hostPart -ieq "localhost")
        if (-not $isLoopback) {
            [System.Net.IPAddress]$parsedIp = $null
            if ([System.Net.IPAddress]::TryParse($hostPart, [ref]$parsedIp)) {
                $isLoopback = [System.Net.IPAddress]::IsLoopback($parsedIp)
            }
        }
        $allowRemote = ($env:DRIVEDECK_ALLOW_REMOTE_ADB_SERVER -ceq "1")
        if ((-not $isLoopback) -and (-not $allowRemote)) {
            throw ("HARD SAFETY BLOCK: Refusing remote ADB_SERVER_SOCKET '{0}' (set DRIVEDECK_ALLOW_REMOTE_ADB_SERVER=1 to permit non-loopback non-blocked server sockets)." -f $sock)
        }
    }
}

function Assert-ValidBenchCliSerial {
    param(
        [AllowEmptyString()][AllowNull()][string]$Serial = "",
        [switch]$ExplicitlyBound,
        [switch]$AllowEmulator
    )
    if ([string]::IsNullOrWhiteSpace($Serial)) {
        if ($ExplicitlyBound) {
            throw "Invalid -Serial parameter: serial cannot be empty or whitespace."
        }
        return ""
    }
    if ($Serial -match '[\x00-\x1F\x7F]') {
        throw "Invalid -Serial parameter: control characters are not allowed."
    }
    $trimmed = $Serial.Trim()
    if ($trimmed.StartsWith("-") -or ($trimmed -cnotmatch '^[A-Za-z0-9\[][A-Za-z0-9._:@\[\]%-]{0,127}\z')) {
        throw ("Invalid -Serial parameter '{0}': contains disallowed leading dash, whitespace, or shell metacharacters." -f $Serial)
    }
    if (Test-ForbiddenAdbSerial -CandidateSerial $trimmed) {
        throw ("HARD SAFETY BLOCK: Refusing to target blocked ADB address '{0}' (DRIVEDECK_BLOCKED_ADB_SERIALS)." -f $trimmed)
    }
    if ((-not $AllowEmulator) -and (Test-EmulatorAdbSerial -CandidateSerial $trimmed)) {
        throw ("HARD SAFETY BLOCK: Refusing to target Android emulator serial '{0}' via bench scripts." -f $trimmed)
    }
    return $trimmed
}

function Save-Utf8File {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [AllowEmptyString()][AllowNull()][string]$Content,
        [switch]$Atomic
    )
    $fullPath = Assert-SafeLocalFilePath -Path $Path
    $parent = Split-Path -Parent $fullPath
    if ($parent -and (-not (Test-Path -LiteralPath $parent))) {
        [System.IO.Directory]::CreateDirectory($parent) | Out-Null
    }
    $text = if ($null -eq $Content) { "" } else { $Content }
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    if (-not $Atomic) {
        [System.IO.File]::WriteAllText($fullPath, $text, $utf8NoBom)
        return
    }
    $tmpPath = "{0}.{1}.{2}.tmp" -f $fullPath, $PID, ([guid]::NewGuid().ToString('N'))
    $bytes = $utf8NoBom.GetBytes($text)
    try {
        $fs = New-Object System.IO.FileStream($tmpPath, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
        try {
            if ($bytes.Length -gt 0) {
                $fs.Write($bytes, 0, $bytes.Length)
            }
            $fs.Flush($true)
        }
        finally {
            $fs.Dispose()
        }
        $maxAttempts = 5
        for ($attempt = 1; $attempt -le $maxAttempts; $attempt++) {
            try {
                [void](Assert-SafeLocalFilePath -Path $fullPath)
                [DriveDeck.Win32BenchNative]::MoveFileAtomicReplace($tmpPath, $fullPath)
                break
            } catch [System.IO.IOException], [System.UnauthorizedAccessException] {
                if ($attempt -ge $maxAttempts) {
                    throw
                }
                Start-Sleep -Milliseconds (50 * $attempt)
            }
        }
    }
    catch {
        if (Test-Path -LiteralPath $tmpPath -PathType Leaf) {
            try {
                [System.IO.File]::Delete($tmpPath)
            } catch {
                Write-Verbose ("Failed to remove temp file '{0}': {1}" -f $tmpPath, $_.Exception.Message)
            }
        }
        throw
    }
}

function Invoke-Adb {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [string]$Serial = "",
        [Parameter(Mandatory = $true)][AllowEmptyString()][string[]]$Arguments,
        [ValidateRange(1, 3600)][int]$TimeoutSec = 120,
        [ValidateRange(1024, 134217728)][int]$MaxOutputBytes = 16777216,
        [switch]$AllowNonZero
    )
    $resolvedAdbPath = Assert-SafeAdbExecutablePath -AdbPath $AdbPath
    Assert-SafeAdbServerSocket
    if ($null -ne $Serial -and $Serial.IndexOf([char]0) -ge 0) {
        throw "Invoke-Adb: Serial contains embedded NUL character."
    }
    if ($null -ne $Serial -and ($Serial -match '[\r\n]')) {
        throw "Invoke-Adb: Serial contains newline characters (CR/LF)."
    }
    foreach ($argItem in $Arguments) {
        if ($null -ne $argItem -and $argItem.IndexOf([char]0) -ge 0) {
            throw "Invoke-Adb: Arguments contain embedded NUL character."
        }
    }

    if (-not [string]::IsNullOrWhiteSpace($Serial)) {
        $trimmedSerial = $Serial.Trim()
        if (Test-ForbiddenAdbSerial -CandidateSerial $trimmedSerial) {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB against forbidden target '{0}'." -f $trimmedSerial)
        }
    }

    $hasExplicitSerialArg = $false
    $explicitSerialArgCount = 0
    $subcommand = ""
    for ($argIdx = 0; $argIdx -lt $Arguments.Count; $argIdx++) {
        $tok = if ($null -eq $Arguments[$argIdx]) { "" } else { $Arguments[$argIdx].Trim() }
        if ($tok -eq "-s") {
            if (($argIdx + 1) -ge $Arguments.Count) {
                throw "HARD SAFETY BLOCK: Missing serial value after ADB global flag '-s'."
            }
            $targetArg = $Arguments[$argIdx + 1]
            if ([string]::IsNullOrWhiteSpace($targetArg)) {
                throw "HARD SAFETY BLOCK: Blank or whitespace serial value after ADB global flag '-s' is not allowed."
            }
            if (-not [string]::IsNullOrWhiteSpace($Serial)) {
                throw ("HARD SAFETY BLOCK: Conflicting serial targeting — cannot combine -Serial '{0}' with '-s {1}' in Arguments." -f $Serial.Trim(), $targetArg)
            }
            $explicitSerialArgCount++
            if ($explicitSerialArgCount -gt 1) {
                throw ("HARD SAFETY BLOCK: Duplicate '-s' serial flag in ADB Arguments ('{0}') is not allowed." -f $targetArg)
            }
            if (Test-ForbiddenAdbSerial -CandidateSerial $targetArg) {
                throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with forbidden -s target '{0}'." -f $targetArg)
            }
            $hasExplicitSerialArg = $true
            $argIdx++
            continue
        }
        if ($tok.Length -gt 2 -and $tok.StartsWith("-s", [System.StringComparison]::OrdinalIgnoreCase)) {
            $targetArg = $tok.Substring(2)
            if ([string]::IsNullOrWhiteSpace($targetArg)) {
                throw "HARD SAFETY BLOCK: Blank or whitespace serial value in ADB global flag '-s' is not allowed."
            }
            if (-not [string]::IsNullOrWhiteSpace($Serial)) {
                throw ("HARD SAFETY BLOCK: Conflicting serial targeting — cannot combine -Serial '{0}' with '{1}' in Arguments." -f $Serial.Trim(), $tok)
            }
            $explicitSerialArgCount++
            if ($explicitSerialArgCount -gt 1) {
                throw ("HARD SAFETY BLOCK: Duplicate '-s' serial flag in ADB Arguments ('{0}') is not allowed." -f $tok)
            }
            if (Test-ForbiddenAdbSerial -CandidateSerial $targetArg) {
                throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with forbidden -s target '{0}'." -f $targetArg)
            }
            $hasExplicitSerialArg = $true
            continue
        }
        if (($tok -eq "-t") -or ($tok.Length -gt 2 -and $tok.StartsWith("-t", [System.StringComparison]::OrdinalIgnoreCase))) {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with global transport-id flag '{0}' (use explicit -Serial instead)." -f $tok)
        }
        if ($tok -eq "-e" -or $tok -eq "-d") {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with implicit-target global flag '{0}' (use explicit -Serial instead)." -f $tok)
        }
        if ($tok -ceq "-H" -or $tok -ceq "-L") {
            if (($argIdx + 1) -ge $Arguments.Count) {
                throw ("HARD SAFETY BLOCK: Missing value after ADB global flag '{0}'." -f $tok)
            }
            $hostArg = $Arguments[$argIdx + 1]
            if ([string]::IsNullOrWhiteSpace($hostArg)) {
                throw ("HARD SAFETY BLOCK: Blank value after ADB global flag '{0}'." -f $tok)
            }
            if (Test-ForbiddenAdbSerial -CandidateSerial $hostArg) {
                throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with forbidden {0} target '{1}'." -f $tok, $hostArg)
            }
            $argIdx++
            continue
        }
        if ($tok.Length -gt 2 -and ($tok.StartsWith("-H", [System.StringComparison]::Ordinal) -or $tok.StartsWith("-L", [System.StringComparison]::Ordinal))) {
            $flagName = $tok.Substring(0, 2)
            $hostArg = $tok.Substring(2)
            if ([string]::IsNullOrWhiteSpace($hostArg)) {
                throw ("HARD SAFETY BLOCK: Blank value in ADB global flag '{0}'." -f $flagName)
            }
            if (Test-ForbiddenAdbSerial -CandidateSerial $hostArg) {
                throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with forbidden {0} target '{1}'." -f $flagName, $hostArg)
            }
            continue
        }
        if ($tok -ceq "-P") {
            if (($argIdx + 1) -ge $Arguments.Count) {
                throw "HARD SAFETY BLOCK: Missing port value after ADB global flag '-P'."
            }
            $portArg = if ($null -eq $Arguments[$argIdx + 1]) { "" } else { $Arguments[$argIdx + 1].Trim() }
            [int]$parsedPort = 0
            if ((-not ($portArg -match '^\d+\z')) -or
                (-not [int]::TryParse($portArg, [System.Globalization.NumberStyles]::None, [System.Globalization.CultureInfo]::InvariantCulture, [ref]$parsedPort)) -or
                $parsedPort -lt 1 -or $parsedPort -gt 65535) {
                throw ("HARD SAFETY BLOCK: Invalid port value '{0}' after ADB global flag '-P'." -f $portArg)
            }
            $argIdx++
            continue
        }
        if ($tok.Length -gt 2 -and $tok.StartsWith("-P", [System.StringComparison]::Ordinal)) {
            $portArg = $tok.Substring(2)
            [int]$parsedPort = 0
            if ((-not ($portArg -match '^\d+\z')) -or
                (-not [int]::TryParse($portArg, [System.Globalization.NumberStyles]::None, [System.Globalization.CultureInfo]::InvariantCulture, [ref]$parsedPort)) -or
                $parsedPort -lt 1 -or $parsedPort -gt 65535) {
                throw ("HARD SAFETY BLOCK: Invalid port value '{0}' in ADB global flag '-P'." -f $portArg)
            }
            continue
        }
        if ($tok -ceq "-a") {
            continue
        }
        if ($tok.StartsWith("-")) {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB with unsupported or clustered global flag '{0}'." -f $tok)
        }
        $subcommand = $tok.ToLowerInvariant()
        if ($subcommand -eq "connect" -or $subcommand -eq "pair") {
            $nextIdx = $argIdx + 1
            if ($nextIdx -lt $Arguments.Count -and $Arguments[$nextIdx] -eq "--") {
                $nextIdx++
            }
            if ($nextIdx -lt $Arguments.Count) {
                $targetArg = $Arguments[$nextIdx]
                if (Test-ForbiddenAdbSerial -CandidateSerial $targetArg) {
                    throw ("HARD SAFETY BLOCK: Refusing to invoke 'adb {0}' against forbidden target '{1}'." -f $subcommand, $targetArg)
                }
            }
        }
        break
    }

    $hostOnlySubcommands = @("devices", "start-server", "kill-server", "version", "help", "connect", "pair", "disconnect", "mdns")
    if ([string]::IsNullOrWhiteSpace($Serial) -and (-not $hasExplicitSerialArg) -and ($subcommand -notin $hostOnlySubcommands)) {
        $envSerial = if ($null -eq $env:ANDROID_SERIAL) { "" } else { $env:ANDROID_SERIAL.Trim() }
        if ([string]::IsNullOrWhiteSpace($envSerial)) {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB subcommand '{0}' without explicit -Serial, -s <serial>, or allowed ANDROID_SERIAL." -f $subcommand)
        }
        if (Test-ForbiddenAdbSerial -CandidateSerial $envSerial) {
            throw ("HARD SAFETY BLOCK: Refusing to invoke ADB while ANDROID_SERIAL targets forbidden device '{0}'." -f $envSerial)
        }
    }

    $fullArgs = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($Serial)) {
        $fullArgs.Add("-s")
        $fullArgs.Add($Serial.Trim())
    }
    foreach ($a in $Arguments) {
        $fullArgs.Add($a)
    }

    $quotedArgs = ($fullArgs | ForEach-Object { Format-WinArg $_ }) -join " "
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $resolvedAdbPath
    $psi.Arguments = $quotedArgs
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = [System.Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [System.Text.Encoding]::UTF8

    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    $procStarted = $false
    $cleanExit = $false
    $jobHandle = [IntPtr]::Zero
    $rootPid = 0
    $rootCreateFt = [long]0
    $stdOutTask = $null
    $stdErrTask = $null
    $outSb = New-Object System.Text.StringBuilder
    $errSb = New-Object System.Text.StringBuilder
    $outBuf = New-Object char[] 4096
    $errBuf = New-Object char[] 4096
    $outBytesUsed = 0L
    $errBytesUsed = 0L
    $stdOutTruncated = $false
    $stdErrTruncated = $false
    $outEof = $false
    $errEof = $false
    $streamDrainTimedOut = $false
    $exitCode = -1
    $stdOut = ""
    $stdErr = ""

    try {
        $jobHandle = [DriveDeck.Win32BenchNative]::CreateKillOnCloseJob()
        [void]$proc.Start()
        $procStarted = $true
        $rootPid = $proc.Id
        $rootCreateFt = [DriveDeck.Win32BenchNative]::GetProcessCreationFileTimeUtc($proc.Handle)
        if ($jobHandle -ne [IntPtr]::Zero) {
            [void][DriveDeck.Win32BenchNative]::AssignProcess($jobHandle, $proc.Handle)
        }
        try {
            $proc.StandardInput.Close()
        } catch {
            Write-Verbose ("Closing redirected ADB stdin failed: {0}" -f $_.Exception.Message)
        }

        $outReader = $proc.StandardOutput
        $errReader = $proc.StandardError
        $stdOutTask = $outReader.ReadAsync($outBuf, 0, $outBuf.Length)
        $stdErrTask = $errReader.ReadAsync($errBuf, 0, $errBuf.Length)

        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        $timeoutMs = [long]$TimeoutSec * 1000L
        $postExitDrainMs = 2000L
        $exitedAtMs = -1L

        while ($true) {
            while ((-not $outEof) -and ($null -ne $stdOutTask) -and $stdOutTask.IsCompleted) {
                if ($stdOutTask.IsFaulted -or $stdOutTask.IsCanceled) {
                    $null = $stdOutTask.Exception
                    $outEof = $true
                    $stdOutTask = $null
                } else {
                    $nOut = $stdOutTask.Result
                    if ($nOut -gt 0) {
                        if (-not $stdOutTruncated) {
                            $chunkBytes = [long][System.Text.Encoding]::UTF8.GetByteCount($outBuf, 0, $nOut)
                            if (($outBytesUsed + $chunkBytes) -le [long]$MaxOutputBytes) {
                                [void]$outSb.Append($outBuf, 0, $nOut)
                                $outBytesUsed += $chunkBytes
                            } else {
                                $remaining = [int]([long]$MaxOutputBytes - $outBytesUsed)
                                if ($remaining -gt 0) {
                                    $takeChars = 0
                                    $accBytes = 0
                                    while ($takeChars -lt $nOut) {
                                        $cb = [System.Text.Encoding]::UTF8.GetByteCount($outBuf, $takeChars, 1)
                                        if (($accBytes + $cb) -gt $remaining) { break }
                                        $accBytes += $cb
                                        $takeChars++
                                    }
                                    if ($takeChars -gt 0) {
                                        [void]$outSb.Append($outBuf, 0, $takeChars)
                                        $outBytesUsed += $accBytes
                                    }
                                }
                                $stdOutTruncated = $true
                                Write-Warning ("ADB stdout exceeded MaxOutputBytes ({0} bytes); truncating remaining output for: {1}" -f $MaxOutputBytes, $quotedArgs)
                            }
                        }
                        $stdOutTask = $outReader.ReadAsync($outBuf, 0, $outBuf.Length)
                    } else {
                        $outEof = $true
                        $stdOutTask = $null
                    }
                }
            }
            while ((-not $errEof) -and ($null -ne $stdErrTask) -and $stdErrTask.IsCompleted) {
                if ($stdErrTask.IsFaulted -or $stdErrTask.IsCanceled) {
                    $null = $stdErrTask.Exception
                    $errEof = $true
                    $stdErrTask = $null
                } else {
                    $nErr = $stdErrTask.Result
                    if ($nErr -gt 0) {
                        if (-not $stdErrTruncated) {
                            $chunkBytes = [long][System.Text.Encoding]::UTF8.GetByteCount($errBuf, 0, $nErr)
                            if (($errBytesUsed + $chunkBytes) -le [long]$MaxOutputBytes) {
                                [void]$errSb.Append($errBuf, 0, $nErr)
                                $errBytesUsed += $chunkBytes
                            } else {
                                $remaining = [int]([long]$MaxOutputBytes - $errBytesUsed)
                                if ($remaining -gt 0) {
                                    $takeChars = 0
                                    $accBytes = 0
                                    while ($takeChars -lt $nErr) {
                                        $cb = [System.Text.Encoding]::UTF8.GetByteCount($errBuf, $takeChars, 1)
                                        if (($accBytes + $cb) -gt $remaining) { break }
                                        $accBytes += $cb
                                        $takeChars++
                                    }
                                    if ($takeChars -gt 0) {
                                        [void]$errSb.Append($errBuf, 0, $takeChars)
                                        $errBytesUsed += $accBytes
                                    }
                                }
                                $stdErrTruncated = $true
                                Write-Warning ("ADB stderr exceeded MaxOutputBytes ({0} bytes); truncating remaining output for: {1}" -f $MaxOutputBytes, $quotedArgs)
                            }
                        }
                        $stdErrTask = $errReader.ReadAsync($errBuf, 0, $errBuf.Length)
                    } else {
                        $errEof = $true
                        $stdErrTask = $null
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
                    try {
                        if ($jobHandle -ne [IntPtr]::Zero) {
                            [DriveDeck.Win32BenchNative]::TerminateAndCloseJob($jobHandle)
                            $jobHandle = [IntPtr]::Zero
                        }
                        [DriveDeck.Win32BenchNative]::KillProcessTreeVerified($rootPid, $rootCreateFt)
                        if (-not $proc.HasExited) { $proc.Kill() }
                        [void]$proc.WaitForExit(2000)
                    } catch {
                        Write-Verbose ("Failed to kill/wait timed-out ADB process tree: {0}" -f $_.Exception.Message)
                    }
                    try { $outReader.Close() } catch { Write-Verbose ("Closing stdout on timeout: {0}" -f $_.Exception.Message) }
                    try { $errReader.Close() } catch { Write-Verbose ("Closing stderr on timeout: {0}" -f $_.Exception.Message) }
                    if ($null -ne $stdOutTask) {
                        try { [void]$stdOutTask.Wait(1000) } catch { Write-Verbose ("Observing stdout task after timeout: {0}" -f $_.Exception.Message) }
                        try { $null = $stdOutTask.Exception } catch { Write-Verbose ("Observing stdout task exception: {0}" -f $_.Exception.Message) }
                        $stdOutTask = $null
                    }
                    if ($null -ne $stdErrTask) {
                        try { [void]$stdErrTask.Wait(1000) } catch { Write-Verbose ("Observing stderr task after timeout: {0}" -f $_.Exception.Message) }
                        try { $null = $stdErrTask.Exception } catch { Write-Verbose ("Observing stderr task exception: {0}" -f $_.Exception.Message) }
                        $stdErrTask = $null
                    }
                    throw ("ADB command timed out after {0}s: {1} {2}" -f $TimeoutSec, $resolvedAdbPath, $quotedArgs)
                }
                $waitStep = [int][Math]::Min(50L, [Math]::Max(1L, $timeoutMs - $elapsed))
            } else {
                if ($exitedAtMs -lt 0L) {
                    $exitedAtMs = $elapsed
                }
                $drainElapsed = $elapsed - $exitedAtMs
                if ($drainElapsed -ge $postExitDrainMs) {
                    $streamDrainTimedOut = $true
                    Write-Warning ("ADB stream reader did not reach EOF within {0}ms after process exit (stdoutEof={1}, stderrEof={2}; preserving captured output): {3}" -f $postExitDrainMs, $outEof, $errEof, $quotedArgs)
                    break
                }
                $waitStep = [int][Math]::Min(50L, [Math]::Max(1L, $postExitDrainMs - $drainElapsed))
            }

            $pendingTasks = New-Object 'System.Collections.Generic.List[System.Threading.Tasks.Task]'
            if ((-not $outEof) -and ($null -ne $stdOutTask)) { $pendingTasks.Add($stdOutTask) }
            if ((-not $errEof) -and ($null -ne $stdErrTask)) { $pendingTasks.Add($stdErrTask) }
            if ($pendingTasks.Count -gt 0) {
                try {
                    [void][System.Threading.Tasks.Task]::WaitAny($pendingTasks.ToArray(), $waitStep)
                } catch {
                    Write-Verbose ("WaitAny on ADB stream tasks returned exception: {0}" -f $_.Exception.Message)
                }
            } else {
                [void]$proc.WaitForExit($waitStep)
            }
        }

        [void]$proc.WaitForExit(1000)
        $exitCode = $proc.ExitCode
        $stdOut = $outSb.ToString()
        $stdErr = $errSb.ToString()
        $cleanExit = $proc.HasExited
    }
    finally {
        if ($procStarted) {
            try {
                if (-not $proc.HasExited) {
                    if ($jobHandle -ne [IntPtr]::Zero) {
                        [DriveDeck.Win32BenchNative]::TerminateAndCloseJob($jobHandle)
                        $jobHandle = [IntPtr]::Zero
                    }
                    [DriveDeck.Win32BenchNative]::KillProcessTreeVerified($rootPid, $rootCreateFt)
                    if (-not $proc.HasExited) { $proc.Kill() }
                    [void]$proc.WaitForExit(2000)
                }
            } catch {
                Write-Verbose ("Cleanup kill of ADB process tree failed: {0}" -f $_.Exception.Message)
            }
            try { $proc.StandardOutput.Close() } catch { Write-Verbose ("Closing ADB stdout in finally: {0}" -f $_.Exception.Message) }
            try { $proc.StandardError.Close() } catch { Write-Verbose ("Closing ADB stderr in finally: {0}" -f $_.Exception.Message) }
        }
        if ($jobHandle -ne [IntPtr]::Zero) {
            try {
                if ($cleanExit) {
                    # BUG-001: Clear JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE on clean exit so an auto-started adb daemon survives.
                    [DriveDeck.Win32BenchNative]::DetachAndCloseJob($jobHandle)
                } else {
                    [DriveDeck.Win32BenchNative]::TerminateAndCloseJob($jobHandle)
                }
            } catch {
                Write-Verbose ("Closing ADB Job handle in finally: {0}" -f $_.Exception.Message)
            }
            $jobHandle = [IntPtr]::Zero
        }
        try {
            $proc.Dispose()
        } catch {
            Write-Verbose ("Disposing ADB process failed: {0}" -f $_.Exception.Message)
        }
        if ($null -ne $stdOutTask) {
            try { [void]$stdOutTask.Wait(250) } catch { Write-Verbose ("Observing stdout task in finally: {0}" -f $_.Exception.Message) }
            try { $null = $stdOutTask.Exception } catch { Write-Verbose ("Observing stdout exception in finally: {0}" -f $_.Exception.Message) }
        }
        if ($null -ne $stdErrTask) {
            try { [void]$stdErrTask.Wait(250) } catch { Write-Verbose ("Observing stderr task in finally: {0}" -f $_.Exception.Message) }
            try { $null = $stdErrTask.Exception } catch { Write-Verbose ("Observing stderr exception in finally: {0}" -f $_.Exception.Message) }
        }
    }

    $normOut = ($stdOut -replace "`r`n", "`n") -replace "`r", "`n"
    $normErr = ($stdErr -replace "`r`n", "`n") -replace "`r", "`n"
    $combined = if ([string]::IsNullOrEmpty($normErr)) {
        $normOut
    } elseif ([string]::IsNullOrEmpty($normOut)) {
        $normErr
    } else {
        $normOut.TrimEnd("`n") + "`n" + $normErr
    }

    $lines = @()
    if (-not [string]::IsNullOrEmpty($normOut)) {
        $lines = @($normOut.TrimEnd("`n") -split "`n")
    }

    $result = [PSCustomObject]@{
        ExitCode            = $exitCode
        StdOut              = $normOut
        StdErr              = $normErr
        Combined            = $combined
        Lines               = $lines
        CommandLine         = ("{0} {1}" -f $resolvedAdbPath, $quotedArgs)
        StreamDrainTimedOut = $streamDrainTimedOut
        StdOutTruncated     = $stdOutTruncated
        StdErrTruncated     = $stdErrTruncated
    }

    if ((-not $AllowNonZero) -and ($exitCode -ne 0)) {
        throw ("ADB failed (exit {0}): {1}`n{2}" -f $exitCode, $result.CommandLine, $combined.Trim())
    }
    return $result
}

function Invoke-AdbShell {
    param(
        [Parameter(Mandatory = $true)][string]$AdbPath,
        [Parameter(Mandatory = $true)][string]$Serial,
        [Parameter(Mandatory = $true)][string]$Command,
        [ValidateRange(1, 3600)][int]$TimeoutSec = 120,
        [switch]$AllowNonZero
    )
    return Invoke-Adb -AdbPath $AdbPath -Serial $Serial -Arguments @("shell", $Command) -TimeoutSec $TimeoutSec -AllowNonZero:$AllowNonZero
}
