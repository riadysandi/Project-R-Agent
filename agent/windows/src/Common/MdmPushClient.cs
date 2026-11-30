using System;
using System.Collections.Generic;
using System.Net;
using System.Net.WebSockets;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;

namespace ProjectR.Agent.Common
{
    public class MdmPushClient : IDisposable
    {
        private readonly Action<string> _logger;
        private readonly Action<string, bool> _onSyncRequested;
        private readonly object _syncLock = new object();
        private readonly Random _rng = new Random();

        private Thread _workerThread;
        private CancellationTokenSource _cts;
        private CancellationTokenSource _reconnectCts;
        private bool _running = false;
        private bool _disposed = false;
        private bool _compatLogged = false;

        private string _serverUrl = "";
        private string _token = "";
        private string _deviceId = "";

        static MdmPushClient()
        {
            // Ensure TLS 1.2 / 1.3 is enabled without any certificate validation bypass.
            try
            {
                ServicePointManager.SecurityProtocol = (SecurityProtocolType)3072 | (SecurityProtocolType)12288;
            }
            catch
            {
                try
                {
                    ServicePointManager.SecurityProtocol = (SecurityProtocolType)3072;
                }
                catch { }
            }
        }

        public MdmPushClient(Action<string> logger, Action<string, bool> onSyncRequested)
        {
            _logger = logger;
            _onSyncRequested = onSyncRequested;
        }

        public void UpdateEndpoint(string serverUrl, string token, string deviceId)
        {
            string cleanUrl = ApiClient.SanitizeUrl(serverUrl);
            string cleanToken = token ?? "";
            string cleanDeviceId = deviceId ?? "";

            bool changed = false;
            bool shouldStart = false;

            lock (_syncLock)
            {
                if (_disposed) return;

                if (!string.Equals(_serverUrl, cleanUrl, StringComparison.OrdinalIgnoreCase) ||
                    !string.Equals(_token, cleanToken, StringComparison.Ordinal) ||
                    !string.Equals(_deviceId, cleanDeviceId, StringComparison.Ordinal))
                {
                    _serverUrl = cleanUrl;
                    _token = cleanToken;
                    _deviceId = cleanDeviceId;
                    changed = true;
                }

                if (!_running && !string.IsNullOrEmpty(_serverUrl) && !string.IsNullOrEmpty(_token) && !string.IsNullOrEmpty(_deviceId))
                {
                    shouldStart = true;
                }
                else if (changed && _running && _reconnectCts != null)
                {
                    try { _reconnectCts.Cancel(); }
                    catch { }
                }
            }

            if (shouldStart)
            {
                Start();
            }
        }

        public void Start()
        {
            lock (_syncLock)
            {
                if (_disposed || _running) return;
                _running = true;
                _cts = new CancellationTokenSource();
                _workerThread = new Thread(RunLoop);
                _workerThread.IsBackground = true;
                _workerThread.Name = "MdmPushClientThread";
                _workerThread.Start();
            }
        }

        public void Stop()
        {
            Thread threadToJoin = null;
            lock (_syncLock)
            {
                if (!_running) return;
                _running = false;
                if (_reconnectCts != null)
                {
                    try { _reconnectCts.Cancel(); }
                    catch { }
                }
                if (_cts != null)
                {
                    try { _cts.Cancel(); }
                    catch { }
                }
                threadToJoin = _workerThread;
            }

            if (threadToJoin != null && threadToJoin.IsAlive)
            {
                try { threadToJoin.Join(3000); }
                catch { }
            }

            lock (_syncLock)
            {
                if (_reconnectCts != null)
                {
                    try { _reconnectCts.Dispose(); }
                    catch { }
                    _reconnectCts = null;
                }
                if (_cts != null)
                {
                    try { _cts.Dispose(); }
                    catch { }
                    _cts = null;
                }
                _workerThread = null;
            }
        }

        public void Dispose()
        {
            lock (_syncLock)
            {
                if (_disposed) return;
                _disposed = true;
            }
            Stop();
        }

        private void RunLoop()
        {
            int backoffSec = 3;

            while (true)
            {
                CancellationToken masterToken;
                string serverUrl;
                string token;
                string deviceId;
                CancellationTokenSource attemptCts;

                lock (_syncLock)
                {
                    if (!_running || _disposed || _cts == null) return;
                    masterToken = _cts.Token;
                    serverUrl = _serverUrl;
                    token = _token;
                    deviceId = _deviceId;

                    if (_reconnectCts != null)
                    {
                        try { _reconnectCts.Dispose(); }
                        catch { }
                    }
                    _reconnectCts = CancellationTokenSource.CreateLinkedTokenSource(masterToken);
                    attemptCts = _reconnectCts;
                }

                if (masterToken.IsCancellationRequested) return;

                if (string.IsNullOrEmpty(serverUrl) || string.IsNullOrEmpty(token) || string.IsNullOrEmpty(deviceId))
                {
                    WaitWithCancel(5000, attemptCts.Token);
                    continue;
                }

                string wsUrl = BuildWebSocketUrl(serverUrl, deviceId);
                if (string.IsNullOrEmpty(wsUrl))
                {
                    WaitWithCancel(10000, attemptCts.Token);
                    continue;
                }

                bool connectedThisAttempt = false;
                bool endpointReloaded = false;

                try
                {
                    using (ClientWebSocket ws = new ClientWebSocket())
                    {
                        ws.Options.SetRequestHeader("X-Agent-Token", token);
                        ws.Options.KeepAliveInterval = TimeSpan.FromSeconds(30);

                        ws.ConnectAsync(new Uri(wsUrl), attemptCts.Token).GetAwaiter().GetResult();
                        connectedThisAttempt = true;
                        backoffSec = 3;
                        Log("[PUSH] Terhubung ke WebSocket MDM: " + wsUrl);

                        ReceiveLoop(ws, attemptCts.Token);
                    }
                }
                catch (Exception ex)
                {
                    if (IsPlatformUnsupportedException(ex))
                    {
                        if (!_compatLogged)
                        {
                            _compatLogged = true;
                            Log("[COMPAT] WebSocket MDM tidak didukung pada OS Windows lawas; menggunakan HTTP polling fallback.");
                        }
                        return;
                    }

                    if (masterToken.IsCancellationRequested)
                    {
                        return;
                    }

                    if (attemptCts.IsCancellationRequested)
                    {
                        endpointReloaded = true;
                        backoffSec = 3;
                        Log("[PUSH] Konfigurasi endpoint MDM berubah, menyambung ulang...");
                    }
                    else
                    {
                        Log("[PUSH] Koneksi WebSocket MDM terputus/gagal: " + GetShortError(ex));
                    }
                }

                if (masterToken.IsCancellationRequested) return;

                if (endpointReloaded)
                {
                    continue;
                }

                if (connectedThisAttempt)
                {
                    backoffSec = 3;
                }

                int jitterSec;
                lock (_syncLock)
                {
                    jitterSec = _rng.Next(0, 16);
                }
                int delaySec = backoffSec + jitterSec;

                WaitWithCancel(delaySec * 1000, masterToken);
                backoffSec = Math.Min(backoffSec * 2, 120);
            }
        }

        private void ReceiveLoop(ClientWebSocket ws, CancellationToken ct)
        {
            byte[] buffer = new byte[8192];
            List<byte> messageBytes = new List<byte>();

            while (ws.State == WebSocketState.Open && !ct.IsCancellationRequested)
            {
                ArraySegment<byte> segment = new ArraySegment<byte>(buffer);
                WebSocketReceiveResult result = ws.ReceiveAsync(segment, ct).GetAwaiter().GetResult();

                if (result.MessageType == WebSocketMessageType.Close)
                {
                    try
                    {
                        ws.CloseAsync(WebSocketCloseStatus.NormalClosure, "Closing", CancellationToken.None).GetAwaiter().GetResult();
                    }
                    catch { }
                    break;
                }

                if (result.MessageType == WebSocketMessageType.Text)
                {
                    if (result.Count > 0)
                    {
                        for (int i = 0; i < result.Count; i++)
                        {
                            messageBytes.Add(buffer[i]);
                        }
                    }

                    if (result.EndOfMessage)
                    {
                        string json = Encoding.UTF8.GetString(messageBytes.ToArray());
                        messageBytes.Clear();
                        HandleIncomingMessage(json);
                    }
                }
                else
                {
                    if (result.EndOfMessage)
                    {
                        messageBytes.Clear();
                    }
                }
            }
        }

        private void HandleIncomingMessage(string json)
        {
            if (string.IsNullOrEmpty(json)) return;

            try
            {
                JavaScriptSerializer ser = new JavaScriptSerializer();
                Dictionary<string, object> msg = ser.Deserialize<Dictionary<string, object>>(json);
                if (msg == null) return;

                object typeObj;
                if (!msg.TryGetValue("type", out typeObj) || typeObj == null) return;

                string msgType = typeObj.ToString();
                if (string.Equals(msgType, "sync_now", StringComparison.OrdinalIgnoreCase))
                {
                    string reason = "";
                    bool forceInventory = false;

                    object payloadObj;
                    if (msg.TryGetValue("payload", out payloadObj) && payloadObj is Dictionary<string, object>)
                    {
                        Dictionary<string, object> payload = (Dictionary<string, object>)payloadObj;

                        object reasonObj;
                        if (payload.TryGetValue("reason", out reasonObj) && reasonObj != null)
                        {
                            reason = reasonObj.ToString();
                        }

                        object forceObj;
                        if (payload.TryGetValue("force_inventory", out forceObj) && forceObj != null)
                        {
                            if (forceObj is bool)
                            {
                                forceInventory = (bool)forceObj;
                            }
                            else
                            {
                                bool parsed;
                                if (bool.TryParse(forceObj.ToString(), out parsed))
                                {
                                    forceInventory = parsed;
                                }
                            }
                        }
                    }

                    if (_onSyncRequested != null)
                    {
                        try
                        {
                            _onSyncRequested(reason, forceInventory);
                        }
                        catch (Exception cbEx)
                        {
                            Log("[PUSH ERROR] Callback sync_now gagal: " + cbEx.Message);
                        }
                    }
                }
            }
            catch (Exception ex)
            {
                Log("[PUSH] Gagal mem-parsing pesan WebSocket: " + ex.Message);
            }
        }

        private static string BuildWebSocketUrl(string serverUrl, string deviceId)
        {
            if (string.IsNullOrEmpty(serverUrl)) return "";

            string wsBase;
            if (serverUrl.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
            {
                wsBase = "wss://" + serverUrl.Substring(8);
            }
            else if (serverUrl.StartsWith("http://", StringComparison.OrdinalIgnoreCase))
            {
                wsBase = "ws://" + serverUrl.Substring(7);
            }
            else
            {
                return "";
            }

            wsBase = wsBase.TrimEnd('/');
            return wsBase + "/remote/ws/mdm?device_id=" + Uri.EscapeDataString(deviceId ?? "");
        }

        private static bool IsPlatformUnsupportedException(Exception ex)
        {
            Exception cur = ex;
            while (cur != null)
            {
                if (cur is PlatformNotSupportedException || cur is NotSupportedException)
                {
                    return true;
                }
                AggregateException agg = cur as AggregateException;
                if (agg != null && agg.InnerExceptions != null)
                {
                    foreach (Exception inner in agg.InnerExceptions)
                    {
                        if (IsPlatformUnsupportedException(inner)) return true;
                    }
                }
                cur = cur.InnerException;
            }
            return false;
        }

        private static string GetShortError(Exception ex)
        {
            Exception cur = ex;
            while (cur.InnerException != null)
            {
                cur = cur.InnerException;
            }
            return cur.Message;
        }

        private static void WaitWithCancel(int milliseconds, CancellationToken ct)
        {
            if (milliseconds <= 0 || ct.IsCancellationRequested) return;
            try
            {
                ct.WaitHandle.WaitOne(milliseconds);
            }
            catch { }
        }

        private void Log(string msg)
        {
            if (_logger != null)
            {
                try { _logger(msg); }
                catch { }
            }
        }
    }
}
