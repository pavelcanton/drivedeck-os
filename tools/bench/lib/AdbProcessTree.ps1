<#
.SYNOPSIS
    Win32 Job Object process-tree lifecycle, atomic directory creation, and ADB executable/socket
    safety guards for bench-common.ps1 (SEC-007, SEC-025, CONCURRENCY-029, CONCURRENCY-042).
#>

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
        [switch]$ExplicitlyBound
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
    if (Test-EmulatorAdbSerial -CandidateSerial $trimmed) {
        throw ("HARD SAFETY BLOCK: Refusing to target Android emulator serial '{0}' via bench scripts." -f $trimmed)
    }
    return $trimmed
}
