using System;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;

namespace ProjectR.Agent.Common
{
    public static class SessionLauncher
    {
        [DllImport("kernel32.dll")]
        private static extern uint WTSGetActiveConsoleSessionId();

        public static uint GetActiveConsoleSessionId()
        {
            return WTSGetActiveConsoleSessionId();
        }

        [DllImport("wtsapi32.dll", SetLastError = true)]
        private static extern bool WTSQueryUserToken(uint sessionId, out IntPtr phToken);

        [DllImport("wtsapi32.dll", SetLastError = true)]
        private static extern bool WTSEnumerateSessions(IntPtr hServer, int Reserved, int Version, out IntPtr ppSessionInfo, out int pCount);

        [DllImport("wtsapi32.dll")]
        private static extern void WTSFreeMemory(IntPtr pMemory);

        [StructLayout(LayoutKind.Sequential)]
        private struct WTS_SESSION_INFO
        {
            public uint SessionID;
            public IntPtr pWinStationName;
            public int State;
        }

        private const int WTSActive = 0;

        [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Auto)]
        private static extern bool DuplicateTokenEx(
            IntPtr hExistingToken,
            uint dwDesiredAccess,
            IntPtr lpTokenAttributes,
            int ImpersonationLevel,
            int TokenType,
            out IntPtr phNewToken);

        [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode, EntryPoint = "CreateProcessAsUserW")]
        private static extern bool CreateProcessAsUser(
            IntPtr hToken,
            string lpApplicationName,
            string lpCommandLine,
            IntPtr lpProcessAttributes,
            IntPtr lpThreadAttributes,
            bool bInheritHandles,
            uint dwCreationFlags,
            IntPtr lpEnvironment,
            string lpCurrentDirectory,
            ref STARTUPINFO lpStartupInfo,
            out PROCESS_INFORMATION lpProcessInformation);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool CloseHandle(IntPtr hObject);

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        private struct OSVERSIONINFOW
        {
            public int dwOSVersionInfoSize;
            public int dwMajorVersion;
            public int dwMinorVersion;
            public int dwBuildNumber;
            public int dwPlatformId;
            [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)]
            public string szCSDVersion;
        }

        [DllImport("ntdll.dll", CharSet = CharSet.Unicode)]
        private static extern int RtlGetVersion(ref OSVERSIONINFOW versionInfo);

        private static bool? _isWin10OrGreater;
        private static bool _loggedLegacySkip;

        /// <summary>
        /// Uses kernel RtlGetVersion (immune to GetVersionEx compatibility shims and WOW64 redirection)
        /// to verify Windows 10 / Server 2016+ (Major >= 10), which is required by Golang 1.21+ runtime.
        /// </summary>
        public static bool IsWindows10OrGreater()
        {
            if (_isWin10OrGreater.HasValue) return _isWin10OrGreater.Value;
            try
            {
                OSVERSIONINFOW osvi = new OSVERSIONINFOW();
                osvi.dwOSVersionInfoSize = Marshal.SizeOf(typeof(OSVERSIONINFOW));
                if (RtlGetVersion(ref osvi) == 0)
                {
                    _isWin10OrGreater = osvi.dwMajorVersion >= 10;
                    return _isWin10OrGreater.Value;
                }
            }
            catch { }
            _isWin10OrGreater = Environment.OSVersion.Version.Major >= 10;
            return _isWin10OrGreater.Value;
        }

        [DllImport("userenv.dll", SetLastError = true)]
        private static extern bool CreateEnvironmentBlock(out IntPtr lpEnvironment, IntPtr hToken, bool bInherit);

        [DllImport("userenv.dll", SetLastError = true)]
        private static extern bool DestroyEnvironmentBlock(IntPtr lpEnvironment);

        [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
        private struct STARTUPINFO
        {
            public int cb;
            public string lpReserved;
            public string lpDesktop;
            public string lpTitle;
            public uint dwX;
            public uint dwY;
            public uint dwXSize;
            public uint dwYSize;
            public uint dwXCountChars;
            public uint dwYCountChars;
            public uint dwFillAttribute;
            public uint dwFlags;
            public short wShowWindow;
            public short cbReserved2;
            public IntPtr lpReserved2;
            public IntPtr hStdInput;
            public IntPtr hStdOutput;
            public IntPtr hStdError;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct PROCESS_INFORMATION
        {
            public IntPtr hProcess;
            public IntPtr hThread;
            public uint dwProcessId;
            public uint dwThreadId;
        }

        private const uint MAXIMUM_ALLOWED = 0x02000000;
        private const int SecurityImpersonation = 2;
        private const int TokenPrimary = 1;
        private const uint CREATE_NO_WINDOW = 0x08000000;
        private const uint NORMAL_PRIORITY_CLASS = 0x00000020;
        private const uint CREATE_UNICODE_ENVIRONMENT = 0x00000400;

        private static readonly object _stateLock = new object();
        private static readonly System.Collections.Generic.Dictionary<string, DateTime> _nextRetryUtc = new System.Collections.Generic.Dictionary<string, DateTime>(StringComparer.OrdinalIgnoreCase);
        private static readonly System.Collections.Generic.Dictionary<string, int> _failCounts = new System.Collections.Generic.Dictionary<string, int>(StringComparer.OrdinalIgnoreCase);
        private static readonly System.Collections.Generic.Dictionary<string, DateTime> _lastLaunchUtc = new System.Collections.Generic.Dictionary<string, DateTime>(StringComparer.OrdinalIgnoreCase);
        private static readonly System.Collections.Generic.HashSet<string> _loggedMissing = new System.Collections.Generic.HashSet<string>(StringComparer.OrdinalIgnoreCase);
        private static bool _loggedNoActiveSession = false;

        private static void RecordLaunchFailure(string processName)
        {
            lock (_stateLock)
            {
                int count = 0;
                _failCounts.TryGetValue(processName, out count);
                count++;
                _failCounts[processName] = count;
                int backoffSec = Math.Min(600, 60 * (1 << Math.Min(count - 1, 3)));
                _nextRetryUtc[processName] = DateTime.UtcNow.AddSeconds(backoffSec);
            }
        }

        private static void RecordLaunchReset(string processName)
        {
            lock (_stateLock)
            {
                _failCounts[processName] = 0;
                _nextRetryUtc.Remove(processName);
            }
        }

        /// <summary>
        /// Cleans up any stale processes in Session 0, and ensures the target process is running
        /// inside the active interactive user console session.
        /// </summary>
        public static bool EnsureProcessRunningInSession(string exePath, string arguments, string processName, Action<string> logger = null)
        {
            try
            {
                if (string.IsNullOrEmpty(exePath) || !File.Exists(exePath))
                {
                    lock (_stateLock)
                    {
                        if (_loggedMissing.Add(processName) && logger != null)
                        {
                            logger("[SESSION] Executable tidak ditemukan (" + processName + "): " + (exePath ?? ""));
                        }
                    }
                    return false;
                }
                lock (_stateLock) { _loggedMissing.Remove(processName); }

                // 1. Check if process is already running in ANY user session
                try
                {
                    Process[] procs = Process.GetProcessesByName(processName);
                    bool alreadyRunning = false;
                    foreach (var p in procs)
                    {
                        try
                        {
                            if (p.SessionId == 0)
                            {
                                p.Kill(); // Clean up accidental Session 0 instance
                            }
                            else
                            {
                                alreadyRunning = true;
                            }
                        }
                        catch
                        {
                            alreadyRunning = true;
                        }
                    }

                    if (alreadyRunning)
                    {
                        RecordLaunchReset(processName);
                        _loggedNoActiveSession = false;
                        return true; // Already running in user session! Do not touch or spawn duplicates!
                    }
                }
                catch { }

                // Rate-limit / backoff if previous launch failed or exited immediately
                lock (_stateLock)
                {
                    DateTime nextRetry;
                    if (_nextRetryUtc.TryGetValue(processName, out nextRetry) && DateTime.UtcNow < nextRetry)
                    {
                        return false;
                    }
                    DateTime lastLaunch;
                    if (_lastLaunchUtc.TryGetValue(processName, out lastLaunch) && (DateTime.UtcNow - lastLaunch).TotalSeconds < 90)
                    {
                        // Process exited within 90s of launch; back off before retrying
                        RecordLaunchFailure(processName);
                        return false;
                    }
                }

                // 2. Query active user console session, falling back to any active RDP/interactive session
                uint activeSessionId = WTSGetActiveConsoleSessionId();
                IntPtr hUserToken = IntPtr.Zero;
                IntPtr hPrimaryToken = IntPtr.Zero;

                try
                {
                    bool hasToken = activeSessionId != 0xFFFFFFFF && activeSessionId != 0 && WTSQueryUserToken(activeSessionId, out hUserToken);
                    if (!hasToken)
                    {
                        IntPtr pSessionInfo = IntPtr.Zero;
                        int sessionCount = 0;
                        if (WTSEnumerateSessions(IntPtr.Zero, 0, 1, out pSessionInfo, out sessionCount) && pSessionInfo != IntPtr.Zero)
                        {
                            try
                            {
                                int dataSize = Marshal.SizeOf(typeof(WTS_SESSION_INFO));
                                for (int i = 0; i < sessionCount; i++)
                                {
                                    WTS_SESSION_INFO siInfo = (WTS_SESSION_INFO)Marshal.PtrToStructure(IntPtr.Add(pSessionInfo, i * dataSize), typeof(WTS_SESSION_INFO));
                                    if (siInfo.SessionID > 0 && siInfo.State == WTSActive && WTSQueryUserToken(siInfo.SessionID, out hUserToken))
                                    {
                                        activeSessionId = siInfo.SessionID;
                                        hasToken = true;
                                        break;
                                    }
                                }
                            }
                            finally
                            {
                                WTSFreeMemory(pSessionInfo);
                            }
                        }
                    }

                    if (!hasToken)
                    {
                        if (!_loggedNoActiveSession)
                        {
                            _loggedNoActiveSession = true;
                            if (logger != null) logger("[SESSION] Belum ada sesi user interaktif aktif (Session " + activeSessionId + ", Win32=" + Marshal.GetLastWin32Error() + ").");
                        }
                        return false;
                    }
                    _loggedNoActiveSession = false;

                    if (!DuplicateTokenEx(hUserToken, MAXIMUM_ALLOWED, IntPtr.Zero, SecurityImpersonation, TokenPrimary, out hPrimaryToken))
                    {
                        hPrimaryToken = hUserToken;
                    }

                    STARTUPINFO si = new STARTUPINFO();
                    si.cb = Marshal.SizeOf(si);
                    si.lpDesktop = @"winsta0\default";

                    PROCESS_INFORMATION pi = new PROCESS_INFORMATION();
                    string cmd = "\"" + exePath + "\"" + (string.IsNullOrEmpty(arguments) ? "" : " " + arguments);

                    IntPtr lpEnv = IntPtr.Zero;
                    try
                    {
                        CreateEnvironmentBlock(out lpEnv, hPrimaryToken, false);
                    }
                    catch { }

                    bool ok = false;
                    try
                    {
                        ok = CreateProcessAsUser(
                            hPrimaryToken,
                            null,
                            cmd,
                            IntPtr.Zero,
                            IntPtr.Zero,
                            false,
                            NORMAL_PRIORITY_CLASS | (lpEnv != IntPtr.Zero ? CREATE_UNICODE_ENVIRONMENT : 0),
                            lpEnv,
                            Path.GetDirectoryName(exePath),
                            ref si,
                            out pi);
                    }
                    finally
                    {
                        if (lpEnv != IntPtr.Zero)
                        {
                            try { DestroyEnvironmentBlock(lpEnv); } catch { }
                        }
                    }

                    if (ok)
                    {
                        lock (_stateLock) { _lastLaunchUtc[processName] = DateTime.UtcNow; }
                        if (logger != null) logger(processName + " successfully launched in User Session " + activeSessionId + " (PID: " + pi.dwProcessId + ").");
                        if (pi.hProcess != IntPtr.Zero) CloseHandle(pi.hProcess);
                        if (pi.hThread != IntPtr.Zero) CloseHandle(pi.hThread);
                        return true;
                    }
                    else
                    {
                        int err = Marshal.GetLastWin32Error();
                        RecordLaunchFailure(processName);
                        if (logger != null) logger("CreateProcessAsUser for " + processName + " failed with Win32 error code: " + err);
                    }
                }
                finally
                {
                    if (hPrimaryToken != IntPtr.Zero) CloseHandle(hPrimaryToken);
                    if (hUserToken != IntPtr.Zero) CloseHandle(hUserToken);
                }
            }
            catch (Exception ex)
            {
                if (logger != null) logger("EnsureProcessRunningInSession (" + processName + ") exception: " + ex.Message);
            }

            return false;
        }

        public static bool EnsureWatcherRunning(string managerExe, Action<string> logger = null)
        {
            return EnsureProcessRunningInSession(managerExe, "--watcher", "ProjectRManager", logger);
        }

        public static bool EnsureRemoteAgentRunning(string remoteAgentExe, Action<string> logger = null)
        {
            return EnsureRemoteAgentRunning(remoteAgentExe, "", "", "", logger);
        }

        public static bool EnsureRemoteAgentRunning(string remoteAgentExe, string serverUrl, string deviceId, string token, Action<string> logger = null)
        {
            if (!IsWindows10OrGreater())
            {
                if (!_loggedLegacySkip)
                {
                    _loggedLegacySkip = true;
                    if (logger != null) logger("[COMPAT] OS Windows lawas (< Windows 10) terdeteksi. Melewati ProjectRRemoteAgent (Golang membutuhkan Windows 10+). Fitur MDM, Inventory & Blokir Website tetap aktif.");
                }
                return false;
            }

            // Do NOT pass --token on command line (avoid CLI/WMI token exposure and run_remote.cmd);
            // ProjectRRemoteAgent reads Token directly from %ProgramData%\ProjectR\Agent\agent.json.
            string args = "";
            if (!string.IsNullOrEmpty(serverUrl) || !string.IsNullOrEmpty(deviceId))
            {
                args = string.Format("--server \"{0}\" --device-id \"{1}\"", serverUrl ?? "", deviceId ?? "");
            }
            return EnsureProcessRunningInSession(remoteAgentExe, args, "ProjectRRemoteAgent", logger);
        }
    }
}
