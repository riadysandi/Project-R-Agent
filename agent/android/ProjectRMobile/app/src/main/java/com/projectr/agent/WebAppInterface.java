package com.projectr.agent;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.webkit.JavascriptInterface;
import org.json.JSONObject;

import java.lang.ref.WeakReference;

public class WebAppInterface {
    private final WeakReference<MainActivity> activityRef;
    private final Context appContext;

    public WebAppInterface(MainActivity activity) {
        this.activityRef = new WeakReference<>(activity);
        this.appContext = activity.getApplicationContext();
    }

    @JavascriptInterface
    public String getAgentConfig() {
        try {
            JSONObject obj = new JSONObject();
            SharedPreferences prefs = appContext.getSharedPreferences("project_r_prefs", Context.MODE_PRIVATE);

            String tag = prefs.getString("asset_tag", "").trim();
            boolean isEnrolled = prefs.getBoolean("is_enrolled", false) && !tag.isEmpty();
            String serverUrl = prefs.getString("server_url", "").trim();
            String token = prefs.getString("token", "").trim();

            obj.put("isEnrolled", isEnrolled);
            obj.put("serverUrl", serverUrl);
            obj.put("token", token);
            obj.put("assetTag", tag);
            obj.put("deviceId", NetworkHelper.getDeviceId(appContext));
            obj.put("hostname", NetworkHelper.getHostname());
            obj.put("model", Build.MANUFACTURER.toUpperCase() + " " + Build.MODEL);
            obj.put("androidVersion", "Android " + Build.VERSION.RELEASE);
            obj.put("version", NetworkHelper.getAppVersion(appContext));
            obj.put("isAdminActive", isDeviceAdminActive());
            obj.put("isOwnerActive", isDeviceOwnerActive());
            obj.put("isLocked", prefs.getBoolean("is_locked", false));
            obj.put("lastHeartbeatSuccessMs", prefs.getLong(HeartbeatService.PREF_LAST_HEARTBEAT_SUCCESS_MS, 0L));
            obj.put("lastHeartbeatAttemptMs", prefs.getLong(HeartbeatService.PREF_LAST_HEARTBEAT_ATTEMPT_MS, 0L));
            obj.put("heartbeatIntervalSec", prefs.getInt(HeartbeatService.PREF_HEARTBEAT_INTERVAL_SEC, 60));
            obj.put("serviceRunning", HeartbeatService.isServiceRunning());
            obj.put("policyStatus", MdmPolicyManager.getPolicyStatusJson(appContext));

            return obj.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    @JavascriptInterface
    public void enroll(String serverUrl, String tag) {
        SharedPreferences prefs = appContext.getSharedPreferences("project_r_prefs", Context.MODE_PRIVATE);
        String token = prefs.getString("token", NetworkHelper.DEFAULT_TOKEN);
        if (token == null || token.trim().isEmpty()) {
            token = NetworkHelper.DEFAULT_TOKEN;
        }
        enroll(serverUrl, token, tag);
    }

    @JavascriptInterface
    public void enroll(String serverUrl, String token, String tag) {
        new Thread(() -> {
            try {
                if (serverUrl == null || serverUrl.trim().isEmpty()) {
                    callback("onEnrollComplete", false, "URL Endpoint Server tidak boleh kosong.");
                    return;
                }
                if (token == null || token.trim().isEmpty()) {
                    callback("onEnrollComplete", false, "Deployment Token tidak boleh kosong.");
                    return;
                }
                if (tag == null || tag.trim().isEmpty()) {
                    callback("onEnrollComplete", false, "Nomor Asset (TAG) tidak boleh kosong.");
                    return;
                }

                String cleanToken = token.trim();
                String cleanUrl = serverUrl.trim().replaceAll("/+$", "");
                String cleanTag = tag.trim();

                JSONObject resp = NetworkHelper.registerDevice(appContext, cleanUrl, cleanToken, cleanTag);
                String status = resp.optString("status", "");

                if ("success".equalsIgnoreCase(status) || "ok".equalsIgnoreCase(status) || resp.has("device_id")) {
                    SharedPreferences prefs = appContext.getSharedPreferences("project_r_prefs", Context.MODE_PRIVATE);
                    prefs.edit()
                            .putBoolean("is_enrolled", true)
                            .putBoolean(MdmPolicyManager.PREF_MDM_UNENROLLED, false)
                            .putString("server_url", cleanUrl)
                            .putString("token", cleanToken)
                            .putString("asset_tag", cleanTag)
                            .apply();

                    MdmPolicyManager.syncBootMirror(appContext);
                    WatchdogJobService.schedulePeriodic(appContext);
                    HeartbeatService.triggerImmediateSync(appContext);
                    callback("onEnrollComplete", true, "Perangkat berhasil didaftarkan ke server Project R!");
                } else {
                    String msg = resp.optString("message", resp.optString("response", "Gagal mendaftarkan perangkat. Periksa token dan URL server."));
                    callback("onEnrollComplete", false, msg);
                }
            } catch (Exception e) {
                callback("onEnrollComplete", false, "Koneksi gagal: " + e.getMessage());
            }
        }).start();
    }

    @JavascriptInterface
    public void syncNow() {
        new Thread(() -> {
            try {
                SharedPreferences prefs = appContext.getSharedPreferences("project_r_prefs", Context.MODE_PRIVATE);
                String serverUrl = prefs.getString("server_url", "").trim();
                String token = prefs.getString("token", NetworkHelper.DEFAULT_TOKEN).trim();
                String tag = prefs.getString("asset_tag", "").trim();

                if (serverUrl.isEmpty() || token.isEmpty() || tag.isEmpty()) {
                    callback("onSyncComplete", false, "URL Server, Token, atau Asset TAG belum diisi di Pengaturan.");
                    return;
                }

                JSONObject resp = NetworkHelper.sendHeartbeat(appContext, serverUrl, token, tag);
                String status = resp.optString("status", "");

                if (!"ok".equalsIgnoreCase(status) && !"success".equalsIgnoreCase(status)) {
                    // Auto-register device if unlinked or unrecognized
                    try {
                        JSONObject reg = NetworkHelper.registerDevice(appContext, serverUrl, token, tag);
                        String regStatus = reg.optString("status", "");
                        if ("success".equalsIgnoreCase(regStatus) || "ok".equalsIgnoreCase(regStatus) || reg.has("device_id")) {
                            prefs.edit().putBoolean("is_enrolled", true).apply();
                            MdmPolicyManager.syncBootMirror(appContext);
                            resp = NetworkHelper.sendHeartbeat(appContext, serverUrl, token, tag);
                            status = resp.optString("status", "");
                        }
                    } catch (Exception ignored) {}
                }

                if ("ok".equalsIgnoreCase(status) || "success".equalsIgnoreCase(status)) {
                    if (MdmPolicyManager.handlePendingActions(appContext, resp.optJSONArray("pending_actions"))) {
                        try {
                            NetworkHelper.sendHeartbeat(appContext, serverUrl, token, tag, null, true);
                        } catch (Exception ignored) {}
                        HeartbeatService.stopServiceCleanly(appContext);
                        callback("onSyncComplete", true, "Perangkat dilepas dari manajemen MDM (Aplikasi Biasa).");
                        return;
                    }
                    if (!MdmPolicyManager.isMdmUnenrolledAndUnprivileged(appContext) && resp.has("policies")) {
                        org.json.JSONArray evals = MdmPolicyManager.applyAndEvaluatePolicies(appContext, resp.getJSONObject("policies"));
                        if (evals.length() > 0) {
                            try {
                                NetworkHelper.sendHeartbeat(appContext, serverUrl, token, tag, evals);
                            } catch (Exception ignored) {}
                        }
                    }
                    callback("onSyncComplete", true, "Sinkronisasi berhasil! Status perangkat ONLINE di Web Portal.");
                } else {
                    String msg = resp.optString("response", resp.optString("message", "Server menolak sinkronisasi (Status: " + status + ")"));
                    callback("onSyncComplete", false, msg);
                }
            } catch (Exception e) {
                callback("onSyncComplete", false, "Koneksi ke server terputus: " + e.getMessage());
            }
        }).start();
    }

    @JavascriptInterface
    public void saveAssetTag(String newTag) {
        new Thread(() -> {
            try {
                if (newTag == null || newTag.trim().isEmpty()) {
                    callback("onSaveTagComplete", false, "Nomor Asset tidak boleh kosong.");
                    return;
                }

                SharedPreferences prefs = appContext.getSharedPreferences("project_r_prefs", Context.MODE_PRIVATE);
                String serverUrl = prefs.getString("server_url", "").trim();
                String token = prefs.getString("token", "");
                if (serverUrl.isEmpty()) {
                    callback("onSaveTagComplete", false, "URL Endpoint Server belum dikonfigurasi.");
                    return;
                }
                String cleanTag = newTag.trim();

                JSONObject resp = NetworkHelper.updateTag(appContext, serverUrl, token, cleanTag);
                String status = resp.optString("status", "");

                if ("success".equalsIgnoreCase(status) || "ok".equalsIgnoreCase(status)) {
                    prefs.edit().putString("asset_tag", cleanTag).apply();
                    MdmPolicyManager.syncBootMirror(appContext);
                    callback("onSaveTagComplete", true, "Nomor Asset berhasil diperbarui di server!");
                } else {
                    String msg = resp.optString("message", "Gagal memperbarui TAG.");
                    callback("onSaveTagComplete", false, msg);
                }
            } catch (Exception e) {
                // If offline, save locally
                SharedPreferences prefs = appContext.getSharedPreferences("project_r_prefs", Context.MODE_PRIVATE);
                prefs.edit().putString("asset_tag", newTag.trim()).apply();
                MdmPolicyManager.syncBootMirror(appContext);
                callback("onSaveTagComplete", true, "TAG disimpan lokal (Offline). Akan disinkronkan saat online.");
            }
        }).start();
    }

    @JavascriptInterface
    public void requestDeviceAdmin() {
        MainActivity act = activityRef.get();
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        act.runOnUiThread(() -> {
            try {
                DevicePolicyManager dpm = (DevicePolicyManager) appContext.getSystemService(Context.DEVICE_POLICY_SERVICE);
                ComponentName adminComponent = new ComponentName(appContext, ProjectRDeviceAdminReceiver.class);
                if (dpm != null && !dpm.isAdminActive(adminComponent)) {
                    Intent intent = new Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN);
                    intent.putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, adminComponent);
                    intent.putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                            "Aktifkan Project R Device Admin untuk melindungi perangkat dari uninstalasi dan mengaktifkan penguncian darurat IT.");
                    act.startActivity(intent);
                }
            } catch (Exception ignored) {}
        });
    }

    @JavascriptInterface
    public boolean isDeviceAdminActive() {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) appContext.getSystemService(Context.DEVICE_POLICY_SERVICE);
            ComponentName adminComponent = new ComponentName(appContext, ProjectRDeviceAdminReceiver.class);
            return dpm != null && dpm.isAdminActive(adminComponent);
        } catch (Exception e) {
            return false;
        }
    }

    @JavascriptInterface
    public boolean isDeviceOwnerActive() {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) appContext.getSystemService(Context.DEVICE_POLICY_SERVICE);
            return dpm != null && dpm.isDeviceOwnerApp(appContext.getPackageName());
        } catch (Exception e) {
            return false;
        }
    }

    @JavascriptInterface
    public void unlockWithPin(String pin) {
        new Thread(() -> {
            try {
                if (pin == null || pin.trim().isEmpty()) {
                    callback("onUnlockAttemptResult", false, "PIN unlock tidak boleh kosong.");
                    return;
                }

                String cleanPin = pin.trim();
                SharedPreferences prefs = appContext.getSharedPreferences("project_r_prefs", Context.MODE_PRIVATE);
                String serverUrl = prefs.getString("server_url", "").trim();
                String cachedPin = prefs.getString("warning_unlock_password", null);

                boolean unlocked = false;
                String responseMessage = "";

                if (!serverUrl.isEmpty()) {
                    try {
                        JSONObject resp = NetworkHelper.unlockScreen(appContext, serverUrl, cleanPin);
                        String status = resp.optString("status", "");
                        if ("success".equalsIgnoreCase(status) || "ok".equalsIgnoreCase(status)) {
                            unlocked = true;
                            responseMessage = resp.optString("message", "Layar perangkat berhasil dibuka kuncinya.");
                            if (resp.has("policies")) {
                                HeartbeatService.applyPolicies(appContext, resp.getJSONObject("policies"));
                            }
                        } else {
                            responseMessage = resp.optString("message", "PIN unlock atau token tidak valid.");
                        }
                    } catch (Exception netEx) {
                        if (cachedPin != null && cachedPin.equalsIgnoreCase(cleanPin)) {
                            unlocked = true;
                            responseMessage = "Layar berhasil dibuka (Otorisasi Offline Valid).";
                        } else {
                            responseMessage = "Gagal memverifikasi ke server: " + netEx.getMessage();
                        }
                    }
                } else if (cachedPin != null && cachedPin.equalsIgnoreCase(cleanPin)) {
                    unlocked = true;
                    responseMessage = "Layar berhasil dibuka (Otorisasi Offline Valid).";
                } else {
                    responseMessage = "URL Endpoint Server belum dikonfigurasi.";
                }

                if (unlocked) {
                    prefs.edit()
                            .putBoolean("is_locked", false)
                            .remove("warning_unlock_password")
                            .apply();
                    MdmPolicyManager.syncBootMirror(appContext);

                    // Send unlock broadcast
                    Intent unlockIntent = new Intent("com.projectr.agent.UNLOCK");
                    unlockIntent.setPackage(appContext.getPackageName());
                    appContext.sendBroadcast(unlockIntent);

                    callback("onUnlockAttemptResult", true, responseMessage);
                } else {
                    callback("onUnlockAttemptResult", false, responseMessage);
                }
            } catch (Exception e) {
                callback("onUnlockAttemptResult", false, "Terjadi kesalahan: " + e.getMessage());
            }
        }).start();
    }

    @JavascriptInterface
    public void callHelpdesk(String phoneNumber) {
        try {
            if (phoneNumber == null || phoneNumber.trim().isEmpty()) {
                return;
            }
            MainActivity act = activityRef.get();
            if (act == null || act.isFinishing() || act.isDestroyed()) return;
            Intent intent = new Intent(Intent.ACTION_DIAL);
            intent.setData(Uri.parse("tel:" + phoneNumber.trim()));
            act.startActivity(intent);
        } catch (Exception ignored) {}
    }

    private void callback(String funcName, boolean success, String message) {
        new Handler(Looper.getMainLooper()).post(() -> {
            MainActivity act = activityRef.get();
            if (act == null || act.isFinishing() || act.isDestroyed()) return;
            String safeMsg = message != null ? message : "";
            String escapedMsg = safeMsg.replace("\\", "\\\\").replace("'", "\\'").replace("\n", " ");
            act.runJs("if (typeof " + funcName + " === 'function') { " + funcName + "(" + success + ", '" + escapedMsg + "'); }");
        });
    }
}
