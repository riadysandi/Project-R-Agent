using System;
using System.IO;
using System.Security.AccessControl;
using System.Security.Cryptography;
using System.Security.Principal;
using System.Text;
using System.Web.Script.Serialization;

namespace ProjectR.Agent.Common
{
    public class LockState
    {
        public bool IsLocked { get; set; }
        public string UnlockPassword { get; set; }
        public string LockedAt { get; set; }
        public bool IsCmdDisabled { get; set; }
        public bool IsTaskMgrDisabled { get; set; }

        public LockState()
        {
            IsLocked = false;
            UnlockPassword = "";
            LockedAt = "";
            IsCmdDisabled = false;
            IsTaskMgrDisabled = false;
        }
    }

    public class AgentRuntimeStatus
    {
        public bool IsConnected { get; set; }
        public string LastHeartbeatAt { get; set; }
        public string LastError { get; set; }
        public int ConsecutiveFailures { get; set; }

        public AgentRuntimeStatus()
        {
            IsConnected = false;
            LastHeartbeatAt = "";
            LastError = "";
            ConsecutiveFailures = 0;
        }
    }

    public class AgentConfig
    {
        public const string CurrentVersion = "2.5.8";
        private const string DpapiPrefix = "dpapi:";
        private static readonly byte[] DpapiEntropy = Encoding.UTF8.GetBytes("ProjectR-Agent-Config-v1");
        private static readonly object _logSync = new object();

        public static bool IsDpapiProtected(string value)
        {
            return !string.IsNullOrEmpty(value) && value.StartsWith(DpapiPrefix, StringComparison.Ordinal);
        }

        public static string ProtectSecret(string plain)
        {
            if (string.IsNullOrEmpty(plain)) return "";
            if (IsDpapiProtected(plain)) return plain;
            try
            {
                byte[] plainBytes = Encoding.UTF8.GetBytes(plain);
                byte[] encBytes = ProtectedData.Protect(plainBytes, DpapiEntropy, DataProtectionScope.LocalMachine);
                return DpapiPrefix + Convert.ToBase64String(encBytes);
            }
            catch
            {
                return plain;
            }
        }

        public static string UnprotectSecret(string stored)
        {
            if (string.IsNullOrEmpty(stored)) return "";
            if (!IsDpapiProtected(stored)) return stored;
            try
            {
                string b64 = stored.Substring(DpapiPrefix.Length);
                byte[] encBytes = Convert.FromBase64String(b64);
                byte[] plainBytes = ProtectedData.Unprotect(encBytes, DpapiEntropy, DataProtectionScope.LocalMachine);
                return Encoding.UTF8.GetString(plainBytes);
            }
            catch
            {
                return "";
            }
        }

        public static void AppendRotatingLog(string fileName, string message, long maxBytes = 5 * 1024 * 1024)
        {
            lock (_logSync)
            {
                try
                {
                    string dir = GetConfigDirectory();
                    string logPath = Path.Combine(dir, fileName);
                    if (File.Exists(logPath))
                    {
                        FileInfo fi = new FileInfo(logPath);
                        if (fi.Length >= maxBytes)
                        {
                            string backupName = Path.GetFileNameWithoutExtension(fileName) + ".1" + Path.GetExtension(fileName);
                            string backupPath = Path.Combine(dir, backupName);
                            if (File.Exists(backupPath))
                            {
                                try { File.Delete(backupPath); } catch { }
                            }
                            try { File.Move(logPath, backupPath); }
                            catch
                            {
                                try { File.WriteAllText(logPath, ""); } catch { }
                            }
                        }
                    }
                    string line = "[" + DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss") + "] " + message + Environment.NewLine;
                    File.AppendAllText(logPath, line, new UTF8Encoding(false));
                }
                catch { }
            }
        }

        public string ServerUrl { get; set; }
        public string Token { get; set; }
        public string Tag { get; set; }
        public string Version { get; set; }
        public string DeviceId { get; set; }
        public int HeartbeatIntervalSeconds { get; set; }
        public string InstalledAt { get; set; }

        public AgentConfig()
        {
            ServerUrl = "";
            Token = "";
            Tag = "";
            Version = CurrentVersion;
            DeviceId = "";
            HeartbeatIntervalSeconds = 60;
            InstalledAt = DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss");
        }

        public static string GetConfigDirectory()
        {
            string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "ProjectR", "Agent");
            if (!Directory.Exists(dir))
            {
                Directory.CreateDirectory(dir);
            }

            try
            {
                // Ensure Users have Write/Modify permissions on the config folder
                DirectoryInfo dInfo = new DirectoryInfo(dir);
                DirectorySecurity dSecurity = dInfo.GetAccessControl();
                SecurityIdentifier usersSid = new SecurityIdentifier(WellKnownSidType.BuiltinUsersSid, null);
                dSecurity.AddAccessRule(new FileSystemAccessRule(
                    usersSid,
                    FileSystemRights.Modify,
                    InheritanceFlags.ContainerInherit | InheritanceFlags.ObjectInherit,
                    PropagationFlags.None,
                    AccessControlType.Allow
                ));
                dInfo.SetAccessControl(dSecurity);
            }
            catch { }

            return dir;
        }

        public static string GetConfigFilePath()
        {
            return Path.Combine(GetConfigDirectory(), "agent.json");
        }

        public static string GetTagFilePath()
        {
            return Path.Combine(GetConfigDirectory(), "asset.tag");
        }

        public static string GetLockFilePath()
        {
            return Path.Combine(GetConfigDirectory(), "lock.json");
        }

        public static string GetPoliciesFilePath()
        {
            return Path.Combine(GetConfigDirectory(), "policies.json");
        }

        public static PolicyData LoadPolicies()
        {
            string path = GetPoliciesFilePath();
            if (File.Exists(path))
            {
                try
                {
                    string json = File.ReadAllText(path, Encoding.UTF8);
                    JavaScriptSerializer ser = new JavaScriptSerializer();
                    PolicyData pol = ser.Deserialize<PolicyData>(json);
                    if (pol != null) return pol;
                }
                catch { }
            }
            return null;
        }

        public static void SavePolicies(PolicyData pol)
        {
            if (pol == null) return;
            try
            {
                string path = GetPoliciesFilePath();
                JavaScriptSerializer ser = new JavaScriptSerializer();
                string json = ser.Serialize(pol);
                File.WriteAllText(path, json, Encoding.UTF8);
            }
            catch { }
        }

        private static LockState _lastValidLockState = null;
        private static readonly object _lockFileSync = new object();

        public static LockState LoadLockState()
        {
            lock (_lockFileSync)
            {
                string path = GetLockFilePath();
                if (File.Exists(path))
                {
                    for (int attempt = 0; attempt < 5; attempt++)
                    {
                        try
                        {
                            using (FileStream fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                            using (StreamReader sr = new StreamReader(fs, Encoding.UTF8))
                            {
                                string json = sr.ReadToEnd();
                                if (!string.IsNullOrEmpty(json) && json.Length > 10)
                                {
                                    JavaScriptSerializer ser = new JavaScriptSerializer();
                                    LockState state = ser.Deserialize<LockState>(json);
                                    if (state != null)
                                    {
                                        state.UnlockPassword = UnprotectSecret(state.UnlockPassword);
                                        _lastValidLockState = state;
                                        return state;
                                    }
                                }
                            }
                        }
                        catch
                        {
                            System.Threading.Thread.Sleep(20);
                        }
                    }

                    if (_lastValidLockState != null)
                    {
                        return _lastValidLockState;
                    }
                }
                else
                {
                    _lastValidLockState = new LockState { IsLocked = false };
                    return _lastValidLockState;
                }

                return _lastValidLockState ?? new LockState();
            }
        }

        public static void SaveLockState(LockState state)
        {
            lock (_lockFileSync)
            {
                string path = GetLockFilePath();
                if (state == null || (!state.IsLocked && !state.IsCmdDisabled && !state.IsTaskMgrDisabled))
                {
                    if (File.Exists(path))
                    {
                        try { File.Delete(path); } catch { }
                    }
                    _lastValidLockState = new LockState { IsLocked = false };
                    return;
                }

                _lastValidLockState = state;

                for (int attempt = 0; attempt < 5; attempt++)
                {
                    try
                    {
                        LockState persistedState = new LockState
                        {
                            IsLocked = state.IsLocked,
                            UnlockPassword = ProtectSecret(state.UnlockPassword),
                            LockedAt = state.LockedAt,
                            IsCmdDisabled = state.IsCmdDisabled,
                            IsTaskMgrDisabled = state.IsTaskMgrDisabled
                        };
                        JavaScriptSerializer ser = new JavaScriptSerializer();
                        string json = ser.Serialize(persistedState);
                        string tmpPath = path + ".tmp";

                        using (FileStream fs = new FileStream(tmpPath, FileMode.Create, FileAccess.Write, FileShare.ReadWrite))
                        using (StreamWriter sw = new StreamWriter(fs, Encoding.UTF8))
                        {
                            sw.Write(json);
                            sw.Flush();
                        }

                        if (File.Exists(path))
                        {
                            File.Copy(tmpPath, path, true);
                            try { File.Delete(tmpPath); } catch { }
                        }
                        else
                        {
                            File.Move(tmpPath, path);
                        }
                        return;
                    }
                    catch
                    {
                        System.Threading.Thread.Sleep(25);
                    }
                }
            }
        }

        public static string GetStatusFilePath()
        {
            return Path.Combine(GetConfigDirectory(), "status.json");
        }

        public static AgentRuntimeStatus LoadStatus()
        {
            string path = GetStatusFilePath();
            if (File.Exists(path))
            {
                try
                {
                    string json = File.ReadAllText(path, Encoding.UTF8);
                    JavaScriptSerializer ser = new JavaScriptSerializer();
                    AgentRuntimeStatus st = ser.Deserialize<AgentRuntimeStatus>(json);
                    if (st != null) return st;
                }
                catch { }
            }
            return new AgentRuntimeStatus();
        }

        public static void SaveStatus(AgentRuntimeStatus status)
        {
            try
            {
                string path = GetStatusFilePath();
                JavaScriptSerializer ser = new JavaScriptSerializer();
                string json = ser.Serialize(status ?? new AgentRuntimeStatus());
                File.WriteAllText(path, json, Encoding.UTF8);
            }
            catch { }
        }

        public static string GetIniFilePath()
        {
            return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "ProjectR", "config.ini");
        }

        private static bool ApplyIniFallback(AgentConfig cfg)
        {
            bool changed = false;
            try
            {
                string iniPath = GetIniFilePath();
                if (!File.Exists(iniPath)) return false;

                string content = null;
                using (FileStream fs = new FileStream(iniPath, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                using (StreamReader sr = new StreamReader(fs, Encoding.UTF8))
                {
                    content = sr.ReadToEnd();
                }

                if (string.IsNullOrEmpty(content)) return false;

                string[] lines = content.Split(new[] { '\r', '\n' }, StringSplitOptions.RemoveEmptyEntries);
                foreach (string rawLine in lines)
                {
                    string line = rawLine.Trim();
                    if (string.IsNullOrEmpty(line) || line.StartsWith(";") || line.StartsWith("#") || line.StartsWith("["))
                        continue;

                    int eqIdx = line.IndexOf('=');
                    if (eqIdx <= 0) continue;

                    string key = line.Substring(0, eqIdx).Trim();
                    string val = line.Substring(eqIdx + 1).Trim();
                    if (string.IsNullOrEmpty(val)) continue;

                    if (string.Equals(key, "ServerUrl", StringComparison.OrdinalIgnoreCase) && string.IsNullOrEmpty(cfg.ServerUrl))
                    {
                        cfg.ServerUrl = val;
                        changed = true;
                    }
                    else if (string.Equals(key, "Token", StringComparison.OrdinalIgnoreCase) && string.IsNullOrEmpty(cfg.Token))
                    {
                        cfg.Token = val;
                        changed = true;
                    }
                    else if ((string.Equals(key, "AssetTag", StringComparison.OrdinalIgnoreCase) || string.Equals(key, "Tag", StringComparison.OrdinalIgnoreCase)) && string.IsNullOrEmpty(cfg.Tag))
                    {
                        cfg.Tag = val;
                        changed = true;
                    }
                }
            }
            catch { }
            return changed;
        }

        public static AgentConfig Load()
        {
            string path = GetConfigFilePath();
            AgentConfig cfg = null;
            bool fileExisted = File.Exists(path);

            if (fileExisted)
            {
                for (int attempt = 0; attempt < 3; attempt++)
                {
                    try
                    {
                        using (FileStream fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.ReadWrite))
                        using (StreamReader sr = new StreamReader(fs, Encoding.UTF8))
                        {
                            string json = sr.ReadToEnd();
                            if (!string.IsNullOrEmpty(json))
                            {
                                JavaScriptSerializer serializer = new JavaScriptSerializer();
                                cfg = serializer.Deserialize<AgentConfig>(json);
                                if (cfg != null) break;
                            }
                        }
                    }
                    catch
                    {
                        System.Threading.Thread.Sleep(25);
                    }
                }
            }

            if (cfg == null)
            {
                cfg = new AgentConfig();
            }

            bool needsSave = false;
            bool tokenWasPlaintext = !string.IsNullOrEmpty(cfg.Token) && !IsDpapiProtected(cfg.Token);
            if (!string.IsNullOrEmpty(cfg.Token))
            {
                cfg.Token = UnprotectSecret(cfg.Token);
            }
            if (tokenWasPlaintext && fileExisted)
            {
                needsSave = true;
            }
            if (cfg.Version != CurrentVersion)
            {
                cfg.Version = CurrentVersion;
                if (fileExisted) needsSave = true;
            }

            string tagFile = GetTagFilePath();
            if (File.Exists(tagFile))
            {
                try
                {
                    string fileTag = File.ReadAllText(tagFile, Encoding.UTF8).Trim();
                    if (!string.IsNullOrEmpty(fileTag))
                    {
                        cfg.Tag = fileTag;
                    }
                }
                catch { }
            }

            if (string.IsNullOrEmpty(cfg.ServerUrl) || string.IsNullOrEmpty(cfg.Token) || string.IsNullOrEmpty(cfg.Tag))
            {
                if (ApplyIniFallback(cfg))
                {
                    needsSave = true;
                }
            }

            // Never overwrite or create agent.json with unconfigured/empty ServerUrl or Token
            if (needsSave && !string.IsNullOrEmpty(cfg.ServerUrl) && !string.IsNullOrEmpty(cfg.Token))
            {
                try { cfg.Save(); } catch { }
            }
            else if (!string.IsNullOrEmpty(cfg.ServerUrl) && !string.IsNullOrEmpty(cfg.Token))
            {
                ScrubTokenFromIni();
            }

            return cfg;
        }

        private static void ScrubTokenFromIni()
        {
            try
            {
                string iniPath = GetIniFilePath();
                if (!File.Exists(iniPath)) return;

                string[] lines = File.ReadAllLines(iniPath, Encoding.UTF8);
                bool hasTokenLine = false;
                var kept = new System.Collections.Generic.List<string>();
                foreach (string line in lines)
                {
                    string trimmed = line.Trim();
                    if (trimmed.StartsWith("Token=", StringComparison.OrdinalIgnoreCase))
                    {
                        hasTokenLine = true;
                        continue;
                    }
                    kept.Add(line);
                }

                if (hasTokenLine)
                {
                    File.WriteAllLines(iniPath, kept.ToArray(), new UTF8Encoding(false));
                }
            }
            catch { }
        }

        public void Save()
        {
            string dir = GetConfigDirectory();
            string path = GetConfigFilePath();

            if (File.Exists(path))
            {
                try { File.SetAttributes(path, FileAttributes.Normal); } catch { }
            }

            var persistedConfig = new
            {
                ServerUrl = this.ServerUrl ?? "",
                Token = ProtectSecret(this.Token),
                Tag = this.Tag ?? "",
                Version = this.Version ?? CurrentVersion,
                DeviceId = this.DeviceId ?? "",
                HeartbeatIntervalSeconds = this.HeartbeatIntervalSeconds,
                InstalledAt = this.InstalledAt ?? ""
            };

            JavaScriptSerializer serializer = new JavaScriptSerializer();
            string json = serializer.Serialize(persistedConfig);
            string tmpPath = path + ".tmp";
            using (FileStream fs = new FileStream(tmpPath, FileMode.Create, FileAccess.Write, FileShare.ReadWrite))
            using (StreamWriter sw = new StreamWriter(fs, new UTF8Encoding(false)))
            {
                sw.Write(json);
                sw.Flush();
            }

            if (File.Exists(path))
            {
                File.Copy(tmpPath, path, true);
                try { File.Delete(tmpPath); } catch { }
            }
            else
            {
                File.Move(tmpPath, path);
            }

            string tagPath = GetTagFilePath();
            if (!string.IsNullOrEmpty(Tag))
            {
                if (File.Exists(tagPath))
                {
                    try { File.SetAttributes(tagPath, FileAttributes.Normal); } catch { }
                }
                File.WriteAllText(tagPath, Tag.Trim(), new UTF8Encoding(false));
            }

            if (!string.IsNullOrEmpty(ServerUrl) && !string.IsNullOrEmpty(Token))
            {
                ScrubTokenFromIni();
            }
        }

        public static bool IsInstalled()
        {
            return File.Exists(GetConfigFilePath());
        }
    }
}
