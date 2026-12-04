using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Runtime.InteropServices;
using System.Web.Script.Serialization;
using Microsoft.Win32;

namespace ProjectR.Agent.Common
{
    public static class DeployExecutor
    {
        private static readonly object _deployLock = new object();
        private static readonly object _queueLock = new object();
        private const int MaxOfflineLogQueue = 100;

        private class QueuedDeployLog
        {
            public string log_url { get; set; }
            public string device_id { get; set; }
            public string status { get; set; }
            public string message { get; set; }
        }

        [DllImport("user32.dll", CharSet = CharSet.Auto, SetLastError = true)]
        private static extern int SystemParametersInfo(int uAction, int uParam, string lpvParam, int fuWinIni);

        private const int SPI_SETDESKWALLPAPER = 20;
        private const int SPIF_UPDATEINIFILE = 0x01;
        private const int SPIF_SENDCHANGE = 0x02;

        public static void ExecuteTasks(List<DeployTaskItem> tasks, AgentConfig cfg, Action<string> logger = null)
        {
            if (tasks == null || tasks.Count == 0) return;

            ThreadPool.QueueUserWorkItem(delegate
            {
                lock (_deployLock)
                {
                    foreach (var task in tasks)
                    {
                        try
                        {
                            if (task == null) continue;

                            if (string.Equals(task.type, "wallpaper", StringComparison.OrdinalIgnoreCase) ||
                                string.Equals(task.slug, "wallpaper", StringComparison.OrdinalIgnoreCase))
                            {
                                ExecuteWallpaperDeploy(task, cfg, logger);
                            }
                            else if (string.Equals(task.type, "powershell_script", StringComparison.OrdinalIgnoreCase) &&
                                     !string.IsNullOrEmpty(task.script_url))
                            {
                                ExecuteScriptDeploy(task, cfg, logger);
                            }
                        }
                        catch (Exception ex)
                        {
                            if (logger != null) logger("Deploy task error [" + (task != null ? task.slug : "") + "]: " + ex.Message);
                        }
                    }
                }
            });
        }

        private static void ExecuteWallpaperDeploy(DeployTaskItem task, AgentConfig cfg, Action<string> logger)
        {
            if (string.IsNullOrEmpty(task.wallpaper_url)) return;

            if (logger != null) logger("[DEPLOY] Menjalankan Wallpaper Enforcer dari: " + task.wallpaper_url);

            string destDir = @"C:\Windows\Web\Wallpaper";
            try
            {
                if (!Directory.Exists(destDir)) Directory.CreateDirectory(destDir);
            }
            catch
            {
                destDir = AgentConfig.GetConfigDirectory();
            }

            string destFile = Path.Combine(destDir, "company_wallpaper.jpg");
            bool shouldDownload = true;

            // 1. Check MD5 hash to skip redundant download
            if (File.Exists(destFile) && !string.IsNullOrEmpty(task.wallpaper_hash) && !task.wallpaper_hash.Equals("unknown", StringComparison.OrdinalIgnoreCase))
            {
                string localHash = GetMd5Hash(destFile);
                if (string.Equals(localHash, task.wallpaper_hash, StringComparison.OrdinalIgnoreCase))
                {
                    shouldDownload = false;
                    if (logger != null) logger("[DEPLOY] Hash wallpaper cocok (" + localHash + "). Melewati pengunduhan ulang.");
                }
            }

            // 2. Download wallpaper file
            if (shouldDownload)
            {
                try
                {
                    ApiClient.DownloadFileWithProxyFallback(task.wallpaper_url, destFile);
                    if (logger != null) logger("[DEPLOY] Berhasil mengunduh wallpaper baru ke: " + destFile);
                }
                catch (Exception ex)
                {
                    if (logger != null) logger("[DEPLOY] Gagal mengunduh wallpaper: " + ex.Message);
                    SendDeployLog(task.log_url, cfg != null ? cfg.Tag : null, "failed", "Gagal mengunduh file: " + ex.Message, cfg != null ? cfg.Token : null);
                    return;
                }
            }

            // 3. Enforce GPO & Personalization Sync Registry
            try
            {
                using (RegistryKey syncKey = Registry.LocalMachine.CreateSubKey(@"SOFTWARE\Policies\Microsoft\Windows\SettingSync"))
                {
                    if (syncKey != null) syncKey.SetValue("DisablePersonalizationSync", 2, RegistryValueKind.DWord);
                }
            }
            catch { }

            // 4. Enforce for all active user profiles in HKEY_USERS
            try
            {
                string[] sids = Registry.Users.GetSubKeyNames();
                if (sids != null)
                {
                    foreach (string sid in sids)
                    {
                        if (sid.StartsWith("S-1-5-21-") && !sid.EndsWith("_Classes"))
                        {
                            try
                            {
                                // System Policy
                                using (RegistryKey pol = Registry.Users.CreateSubKey(sid + @"\Software\Microsoft\Windows\CurrentVersion\Policies\System"))
                                {
                                    if (pol != null)
                                    {
                                        pol.SetValue("Wallpaper", destFile, RegistryValueKind.String);
                                        pol.SetValue("WallpaperStyle", "2", RegistryValueKind.String); // 2 = Stretch
                                    }
                                }

                                // Desktop Control Panel
                                using (RegistryKey cp = Registry.Users.CreateSubKey(sid + @"\Control Panel\Desktop"))
                                {
                                    if (cp != null)
                                    {
                                        cp.SetValue("Wallpaper", destFile, RegistryValueKind.String);
                                        cp.SetValue("WallpaperStyle", "2", RegistryValueKind.String);
                                    }
                                }

                                // Clear Windows wallpaper theme cache
                                try
                                {
                                    using (RegistryKey profKey = Registry.LocalMachine.OpenSubKey(@"SOFTWARE\Microsoft\Windows NT\CurrentVersion\ProfileList\" + sid))
                                    {
                                        if (profKey != null)
                                        {
                                            string profPath = profKey.GetValue("ProfileImagePath") as string;
                                            if (!string.IsNullOrEmpty(profPath))
                                            {
                                                string transcoded = Path.Combine(profPath, @"AppData\Roaming\Microsoft\Windows\Themes\TranscodedWallpaper");
                                                if (File.Exists(transcoded)) try { File.Delete(transcoded); } catch { }
                                                string cachedDir = Path.Combine(profPath, @"AppData\Roaming\Microsoft\Windows\Themes\CachedFiles");
                                                if (Directory.Exists(cachedDir))
                                                {
                                                    foreach (var f in Directory.GetFiles(cachedDir)) { try { File.Delete(f); } catch { } }
                                                }
                                            }
                                        }
                                    }
                                }
                                catch { }
                            }
                            catch { }
                        }
                    }
                }
            }
            catch { }

            // 5. Enforce for Default User (New Users)
            try
            {
                ProcessStartInfo loadPsi = new ProcessStartInfo("reg.exe", "load \"HKU\\DefaultUser\" \"C:\\Users\\Default\\NTUSER.DAT\"")
                {
                    CreateNoWindow = true,
                    UseShellExecute = false
                };
                using (Process regLoad = Process.Start(loadPsi))
                {
                    if (regLoad != null)
                    {
                        if (!regLoad.WaitForExit(3000))
                        {
                            try { regLoad.Kill(); } catch { }
                        }
                        using (RegistryKey defPol = Registry.Users.CreateSubKey(@"DefaultUser\Software\Microsoft\Windows\CurrentVersion\Policies\System"))
                        {
                            if (defPol != null)
                            {
                                defPol.SetValue("Wallpaper", destFile, RegistryValueKind.String);
                                defPol.SetValue("WallpaperStyle", "2", RegistryValueKind.String);
                            }
                        }
                        using (RegistryKey defCp = Registry.Users.CreateSubKey(@"DefaultUser\Control Panel\Desktop"))
                        {
                            if (defCp != null)
                            {
                                defCp.SetValue("Wallpaper", destFile, RegistryValueKind.String);
                                defCp.SetValue("WallpaperStyle", "2", RegistryValueKind.String);
                            }
                        }
                        ProcessStartInfo unloadPsi = new ProcessStartInfo("reg.exe", "unload \"HKU\\DefaultUser\"")
                        {
                            CreateNoWindow = true,
                            UseShellExecute = false
                        };
                        using (Process regUnload = Process.Start(unloadPsi))
                        {
                            if (regUnload != null && !regUnload.WaitForExit(3000))
                            {
                                try { regUnload.Kill(); } catch { }
                            }
                        }
                    }
                }
            }
            catch { }

            // 6. Force immediate desktop refresh in interactive user session
            try
            {
                SystemParametersInfo(SPI_SETDESKWALLPAPER, 0, destFile, SPIF_UPDATEINIFILE | SPIF_SENDCHANGE);
            }
            catch { }

            try
            {
                ProcessStartInfo rfPsi = new ProcessStartInfo("RUNDLL32.EXE", "user32.dll,UpdatePerUserSystemParameters")
                {
                    CreateNoWindow = true,
                    UseShellExecute = false
                };
                using (Process p = Process.Start(rfPsi))
                {
                    if (p != null && !p.WaitForExit(3000))
                    {
                        try { p.Kill(); } catch { }
                    }
                }
            }
            catch { }

            // 7. Send Deploy Log back to server
            string msg = shouldDownload ? "Wallpaper diunduh dan dipasang secara sukses." : "Hash wallpaper cocok, kebijakan wallpaper diperbarui.";
            string devId = Environment.MachineName;
            SendDeployLog(task.log_url, devId, "success", msg);
            if (logger != null) logger("[DEPLOY] Sukses menerapkan wallpaper! Laporan dikirim ke server.");
        }

        private static void ExecuteScriptDeploy(DeployTaskItem task, AgentConfig cfg, Action<string> logger)
        {
            if (logger != null) logger("[DEPLOY] Menjalankan Script Deployment: " + task.title + " (" + task.slug + ")");

            string tmpDir = Path.Combine(AgentConfig.GetConfigDirectory(), "tmp");
            if (!Directory.Exists(tmpDir)) Directory.CreateDirectory(tmpDir);
            string tempPs1 = Path.Combine(tmpDir, "projectr_deploy_" + task.slug + "_" + Guid.NewGuid().ToString("N").Substring(0, 8) + ".ps1");
            try
            {
                string expectedSha256 = ApiClient.DownloadFileWithProxyFallback(
                    task.script_url,
                    tempPs1,
                    cfg != null ? cfg.Token : null,
                    null,
                    false,
                    "X-Script-SHA256");

                string scriptContent = File.Exists(tempPs1) ? File.ReadAllText(tempPs1, Encoding.UTF8) : "";
                string trimmedContent = (scriptContent ?? "").TrimStart();
                if (string.IsNullOrWhiteSpace(trimmedContent) ||
                    trimmedContent.StartsWith("<!DOCTYPE", StringComparison.OrdinalIgnoreCase) ||
                    trimmedContent.StartsWith("<html", StringComparison.OrdinalIgnoreCase))
                {
                    throw new Exception("Konten skrip tidak valid atau kosong.");
                }

                if (!string.IsNullOrEmpty(expectedSha256))
                {
                    string actualSha256 = GetSha256Hash(tempPs1);
                    if (!string.Equals(actualSha256, expectedSha256.Trim(), StringComparison.OrdinalIgnoreCase))
                    {
                        throw new Exception("Verifikasi SHA-256 skrip gagal (korup atau berubah saat transfer).");
                    }
                }

                ProcessStartInfo psi = new ProcessStartInfo();
                psi.FileName = "powershell.exe";
                psi.Arguments = "-NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -File \"" + tempPs1 + "\"";
                psi.CreateNoWindow = true;
                psi.UseShellExecute = false;

                using (Process p = Process.Start(psi))
                {
                    if (!p.WaitForExit(180000)) // 3 minutes max
                    {
                        try { p.Kill(); } catch { }
                        SendDeployLog(task.log_url, Environment.MachineName, "failed", "Script " + task.slug + " timeout melebihi 3 menit dan dihentikan.", cfg != null ? cfg.Token : null);
                        if (logger != null) logger("[DEPLOY] Script " + task.slug + " timeout melebihi 3 menit dan dihentikan.");
                        return;
                    }
                    int exitCode = p.ExitCode;
                    string devId = Environment.MachineName;
                    string token = cfg != null ? cfg.Token : null;
                    if (exitCode == 0)
                    {
                        SendDeployLog(task.log_url, devId, "success", "Script " + task.slug + " berhasil dieksekusi.", token);
                        if (logger != null) logger("[DEPLOY] Script " + task.slug + " selesai dieksekusi dengan sukses.");
                    }
                    else
                    {
                        SendDeployLog(task.log_url, devId, "failed", "Script " + task.slug + " keluar dengan kode error: " + exitCode, token);
                        if (logger != null) logger("[DEPLOY] Script " + task.slug + " gagal dengan kode error: " + exitCode);
                    }
                }
            }
            catch (Exception ex)
            {
                if (logger != null) logger("[DEPLOY] Eksekusi script gagal: " + ex.Message);
                string devId = Environment.MachineName;
                SendDeployLog(task.log_url, devId, "failed", "Eksekusi script gagal: " + ex.Message, cfg != null ? cfg.Token : null);
            }
            finally
            {
                if (File.Exists(tempPs1))
                {
                    try { File.Delete(tempPs1); } catch { }
                }
            }
        }

        private static string GetQueueFilePath()
        {
            return Path.Combine(AgentConfig.GetConfigDirectory(), "deploy_log_queue.json");
        }

        private static List<QueuedDeployLog> LoadQueuedLogs()
        {
            try
            {
                string path = GetQueueFilePath();
                if (!File.Exists(path)) return new List<QueuedDeployLog>();
                string json = File.ReadAllText(path, Encoding.UTF8);
                if (string.IsNullOrWhiteSpace(json)) return new List<QueuedDeployLog>();
                JavaScriptSerializer ser = new JavaScriptSerializer();
                return ser.Deserialize<List<QueuedDeployLog>>(json) ?? new List<QueuedDeployLog>();
            }
            catch
            {
                return new List<QueuedDeployLog>();
            }
        }

        private static void SaveQueuedLogs(List<QueuedDeployLog> items)
        {
            try
            {
                string path = GetQueueFilePath();
                if (items == null || items.Count == 0)
                {
                    if (File.Exists(path)) File.Delete(path);
                    return;
                }
                if (items.Count > MaxOfflineLogQueue)
                {
                    items = items.GetRange(items.Count - MaxOfflineLogQueue, MaxOfflineLogQueue);
                }
                JavaScriptSerializer ser = new JavaScriptSerializer();
                File.WriteAllText(path, ser.Serialize(items), new UTF8Encoding(false));
            }
            catch { }
        }

        private static void EnqueueDeployLog(string logUrl, string deviceId, string status, string message)
        {
            if (string.IsNullOrEmpty(logUrl)) return;
            lock (_queueLock)
            {
                var list = LoadQueuedLogs();
                list.Add(new QueuedDeployLog
                {
                    log_url = logUrl,
                    device_id = deviceId ?? Environment.MachineName,
                    status = status ?? "info",
                    message = message ?? ""
                });
                SaveQueuedLogs(list);
            }
        }

        public static void FlushPendingLogs(string token, Action<string> logger = null)
        {
            List<QueuedDeployLog> pending;
            lock (_queueLock)
            {
                pending = LoadQueuedLogs();
                if (pending.Count == 0) return;
                SaveQueuedLogs(new List<QueuedDeployLog>());
            }

            var remaining = new List<QueuedDeployLog>();
            foreach (var item in pending)
            {
                if (!TryPostDeployLog(item.log_url, item.device_id, item.status, item.message, token))
                {
                    remaining.Add(item);
                }
            }

            if (remaining.Count > 0)
            {
                lock (_queueLock)
                {
                    var current = LoadQueuedLogs();
                    remaining.AddRange(current);
                    SaveQueuedLogs(remaining);
                }
            }
            else if (logger != null)
            {
                logger("[DEPLOY] Berhasil mengirim ulang " + pending.Count + " antrean log deploy offline.");
            }
        }

        private static bool TryPostDeployLog(string logUrl, string deviceId, string status, string message, string token = null)
        {
            if (string.IsNullOrEmpty(logUrl)) return true;
            for (int attempt = 0; attempt < 2; attempt++)
            {
                try
                {
                    JavaScriptSerializer ser = new JavaScriptSerializer();
                    string json = ser.Serialize(new
                    {
                        device_id = deviceId ?? Environment.MachineName,
                        status = status ?? "info",
                        message = message ?? ""
                    });
                    byte[] bytes = Encoding.UTF8.GetBytes(json);

                    HttpWebRequest req = (HttpWebRequest)WebRequest.Create(logUrl);
                    req.Method = "POST";
                    req.ContentType = "application/json; charset=utf-8";
                    if (!string.IsNullOrEmpty(token))
                    {
                        req.Headers["X-Agent-Token"] = token;
                    }
                    req.Timeout = 8000;
                    req.ContentLength = bytes.Length;
                    ApiClient.ConfigureProxy(req, logUrl, attempt == 1);

                    using (Stream stream = req.GetRequestStream())
                    {
                        stream.Write(bytes, 0, bytes.Length);
                    }

                    using (WebResponse resp = req.GetResponse()) { }
                    return true;
                }
                catch
                {
                    if (attempt == 1) return false;
                }
            }
            return false;
        }

        private static void SendDeployLog(string logUrl, string deviceId, string status, string message, string token = null)
        {
            if (string.IsNullOrEmpty(logUrl)) return;
            if (!TryPostDeployLog(logUrl, deviceId, status, message, token))
            {
                EnqueueDeployLog(logUrl, deviceId, status, message);
            }
        }

        private static string GetSha256Hash(string filePath)
        {
            try
            {
                using (SHA256 sha = SHA256.Create())
                {
                    using (FileStream stream = File.OpenRead(filePath))
                    {
                        byte[] hash = sha.ComputeHash(stream);
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < hash.Length; i++)
                        {
                            sb.Append(hash[i].ToString("x2"));
                        }
                        return sb.ToString();
                    }
                }
            }
            catch
            {
                return "";
            }
        }

        private static string GetMd5Hash(string filePath)
        {
            try
            {
                using (MD5 md5 = MD5.Create())
                {
                    using (FileStream stream = File.OpenRead(filePath))
                    {
                        byte[] hash = md5.ComputeHash(stream);
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < hash.Length; i++)
                        {
                            sb.Append(hash[i].ToString("x2"));
                        }
                        return sb.ToString();
                    }
                }
            }
            catch
            {
                return "";
            }
        }
    }
}
