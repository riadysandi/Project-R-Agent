package com.projectr.agent;

import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

public class AutoUpdateManager {
    private static final String TAG = "ProjectROTA";
    private static final String PREF_OTA_FAILED_VER = "ota_failed_version";
    private static final String PREF_OTA_FAILED_COUNT = "ota_failed_count";
    private static final String PREF_OTA_NEXT_RETRY_MS = "ota_next_retry_at_ms";
    private static final long STALE_UPDATING_TIMEOUT_MS = 10L * 60L * 1000L;
    private static final long[] FAILURE_BACKOFF_MS = new long[] {
            3_600_000L,   // 1 jam
            10_800_000L,  // 3 jam
            21_600_000L   // 6 jam
    };

    private static volatile boolean isUpdating = false;
    private static volatile long updatingStartedAtMs = 0L;
    private static volatile String activeTargetVersion = "";
    private static volatile String lastNonDoSkipVersion = "";

    public static synchronized boolean isUpdating() {
        if (isUpdating && updatingStartedAtMs > 0L
                && (System.currentTimeMillis() - updatingStartedAtMs) > STALE_UPDATING_TIMEOUT_MS) {
            Log.w(TAG, "Resetting stale OTA updating lock after timeout.");
            isUpdating = false;
            updatingStartedAtMs = 0L;
        }
        return isUpdating;
    }

    public static synchronized void setUpdating(boolean updating) {
        isUpdating = updating;
        updatingStartedAtMs = updating ? System.currentTimeMillis() : 0L;
    }

    public static void recordOtaResult(Context context, boolean success) {
        String targetVer;
        synchronized (AutoUpdateManager.class) {
            targetVer = activeTargetVersion;
            isUpdating = false;
            updatingStartedAtMs = 0L;
        }
        if (context == null || !MdmPolicyManager.isUserUnlocked(context)) return;
        try {
            android.content.SharedPreferences prefs = context.getSharedPreferences(MdmPolicyManager.PREFS_NAME, Context.MODE_PRIVATE);
            if (success) {
                prefs.edit()
                        .remove(PREF_OTA_FAILED_VER)
                        .remove(PREF_OTA_FAILED_COUNT)
                        .remove(PREF_OTA_NEXT_RETRY_MS)
                        .apply();
            } else if (targetVer != null && !targetVer.isEmpty()) {
                String prevVer = prefs.getString(PREF_OTA_FAILED_VER, "");
                int count = targetVer.equals(prevVer) ? prefs.getInt(PREF_OTA_FAILED_COUNT, 0) : 0;
                int idx = Math.min(count, FAILURE_BACKOFF_MS.length - 1);
                long delayMs = FAILURE_BACKOFF_MS[idx];
                prefs.edit()
                        .putString(PREF_OTA_FAILED_VER, targetVer)
                        .putInt(PREF_OTA_FAILED_COUNT, count + 1)
                        .putLong(PREF_OTA_NEXT_RETRY_MS, System.currentTimeMillis() + delayMs)
                        .apply();
                Log.w(TAG, "OTA v" + targetVer + " gagal (attempt=" + (count + 1) + "); retry ditunda " + (delayMs / 60000L) + " menit.");
            }
        } catch (Exception e) {
            Log.w(TAG, "recordOtaResult error: " + e.getMessage());
        }
    }

    public static void recordPendingUserAction(Context context) {
        String targetVer;
        synchronized (AutoUpdateManager.class) {
            targetVer = activeTargetVersion;
            isUpdating = false;
            updatingStartedAtMs = 0L;
        }
        if (context == null || !MdmPolicyManager.isUserUnlocked(context) || targetVer == null || targetVer.isEmpty()) {
            return;
        }
        try {
            long delayMs = FAILURE_BACKOFF_MS[FAILURE_BACKOFF_MS.length - 1];
            context.getSharedPreferences(MdmPolicyManager.PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(PREF_OTA_FAILED_VER, targetVer)
                    .putInt(PREF_OTA_FAILED_COUNT, FAILURE_BACKOFF_MS.length)
                    .putLong(PREF_OTA_NEXT_RETRY_MS, System.currentTimeMillis() + delayMs)
                    .apply();
        } catch (Exception ignored) {}
    }

    public static boolean isVersionNewer(String serverVerStr, String currentVerStr) {
        if (serverVerStr == null || serverVerStr.trim().isEmpty() ||
            currentVerStr == null || currentVerStr.trim().isEmpty()) {
            return false;
        }

        try {
            String cleanServer = serverVerStr.trim().replaceAll("^[vV]", "");
            String cleanCurrent = currentVerStr.trim().replaceAll("^[vV]", "");

            String[] sParts = cleanServer.split("\\.");
            String[] cParts = cleanCurrent.split("\\.");

            int maxLen = Math.max(sParts.length, cParts.length);
            for (int i = 0; i < maxLen; i++) {
                int sNum = (i < sParts.length) ? Integer.parseInt(sParts[i].replaceAll("\\D+", "")) : 0;
                int cNum = (i < cParts.length) ? Integer.parseInt(cParts[i].replaceAll("\\D+", "")) : 0;
                if (sNum > cNum) return true;
                if (sNum < cNum) return false;
            }
            return false;
        } catch (Exception e) {
            return !serverVerStr.trim().equalsIgnoreCase(currentVerStr.trim());
        }
    }

    public static void checkAndTriggerUpdate(Context context, String serverUrl, String serverVersion, String apkDownloadUrl) {
        if (context == null || serverUrl == null || serverUrl.trim().isEmpty()) return;
        if (isUpdating()) {
            Log.d(TAG, "Proses update sedang berjalan, lewati pengecekan.");
            return;
        }

        String currentVersion = "2.4.12";
        try {
            PackageInfo pInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            currentVersion = pInfo.versionName;
        } catch (PackageManager.NameNotFoundException ignored) {}

        if (!isVersionNewer(serverVersion, currentVersion)) {
            return;
        }

        String normalizedTarget = serverVersion.trim().replaceAll("^[vV]", "");
        DevicePolicyManager dpm = (DevicePolicyManager) context.getSystemService(Context.DEVICE_POLICY_SERVICE);
        if (!MdmPolicyManager.isDeviceOwner(dpm, context.getPackageName())) {
            if (!normalizedTarget.equals(lastNonDoSkipVersion)) {
                lastNonDoSkipVersion = normalizedTarget;
                Log.i(TAG, "Lewati silent OTA v" + normalizedTarget + ": perangkat bukan Device Owner (hindari loop unduh & prompt berulang).");
            }
            return;
        }

        if (MdmPolicyManager.isUserUnlocked(context)) {
            android.content.SharedPreferences prefs = context.getSharedPreferences(MdmPolicyManager.PREFS_NAME, Context.MODE_PRIVATE);
            String failedVer = prefs.getString(PREF_OTA_FAILED_VER, "");
            long nextRetryMs = prefs.getLong(PREF_OTA_NEXT_RETRY_MS, 0L);
            if (normalizedTarget.equals(failedVer) && System.currentTimeMillis() < nextRetryMs) {
                return;
            }
        }

        Log.i(TAG, "Terdeteksi rilis APK baru di server: v" + serverVersion + " (versi saat ini: v" + currentVersion + "). Memulai Silent OTA Auto-Update...");
        synchronized (AutoUpdateManager.class) {
            activeTargetVersion = normalizedTarget;
            setUpdating(true);
        }

        Context appCtx = context.getApplicationContext();
        new Thread(() -> {
            try {
                String downloadUrl = apkDownloadUrl;
                if (downloadUrl == null || downloadUrl.trim().isEmpty()) {
                    downloadUrl = serverUrl.replaceAll("/+$", "") + "/api/agent/download/apk";
                }

                performSilentInstall(appCtx, serverUrl, downloadUrl);
            } catch (Exception e) {
                Log.e(TAG, "Silent OTA Auto-update gagal: " + e.getMessage(), e);
                recordOtaResult(appCtx, false);
            }
        }).start();
    }

    private static String fetchExpectedApkSha256(String serverUrl, String downloadEndpoint) throws Exception {
        String manifestUrl = serverUrl.replaceAll("/+$", "") + "/api/agent/manifest";
        URL url = new URL(manifestUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept", "application/json");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(15000);
        conn.setInstanceFollowRedirects(true);

        int code = conn.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            throw new Exception("HTTP error code: " + code + " saat mengambil manifest OTA");
        }

        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
        } finally {
            conn.disconnect();
        }

        JSONObject manifest = new JSONObject(sb.toString());
        JSONArray files = manifest.optJSONArray("files");
        if (files == null) {
            throw new Exception("Manifest OTA tidak memiliki daftar files");
        }

        String requestedName = "";
        int lastSlash = downloadEndpoint.lastIndexOf('/');
        if (lastSlash >= 0 && lastSlash < downloadEndpoint.length() - 1) {
            String candidate = downloadEndpoint.substring(lastSlash + 1).split("\\?")[0];
            if (candidate.toLowerCase(Locale.US).endsWith(".apk")) {
                requestedName = candidate;
            }
        }

        String fallbackApkSha = "";
        for (int i = 0; i < files.length(); i++) {
            JSONObject entry = files.optJSONObject(i);
            if (entry == null) continue;
            String name = entry.optString("name", "").trim();
            String sha = entry.optString("sha256", "").trim().toLowerCase(Locale.US);
            if (!sha.matches("^[0-9a-f]{64}$")) continue;

            if (!requestedName.isEmpty() && name.equalsIgnoreCase(requestedName)) {
                return sha;
            }
            if (name.equalsIgnoreCase("ProjectR-Mobile-Guardian.apk")) {
                return sha;
            }
            if (name.toLowerCase(Locale.US).endsWith(".apk") && fallbackApkSha.isEmpty()) {
                fallbackApkSha = sha;
            }
        }

        if (!fallbackApkSha.isEmpty()) {
            return fallbackApkSha;
        }
        throw new Exception("SHA-256 APK tidak ditemukan di manifest OTA (fail-closed)");
    }

    private static String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return hex.toString();
    }

    private static void performSilentInstall(Context context, String serverUrl, String downloadEndpoint) throws Exception {
        String expectedSha256 = fetchExpectedApkSha256(serverUrl, downloadEndpoint);
        Log.i(TAG, "Manifest SHA-256 terverifikasi siap: " + expectedSha256.substring(0, 12) + "...");

        Log.i(TAG, "Mengunduh APK pembaruan dari: " + downloadEndpoint);
        URL url = new URL(downloadEndpoint);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(45000);
        conn.setInstanceFollowRedirects(true);

        int code = conn.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            conn.disconnect();
            throw new Exception("HTTP error code: " + code + " saat mengunduh APK");
        }

        int contentLength = conn.getContentLength();
        Log.i(TAG, "Ukuran paket pembaruan: " + contentLength + " bytes. Membuka PackageInstaller Session...");

        PackageManager pm = context.getPackageManager();
        PackageInstaller installer = pm.getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(context.getPackageName());

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }

        int sessionId = installer.createSession(params);
        PackageInstaller.Session session = installer.openSession(sessionId);

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = conn.getInputStream();
                 OutputStream out = session.openWrite("projectr_ota_update", 0, contentLength > 0 ? contentLength : -1)) {
                byte[] buffer = new byte[65536];
                int read;
                long totalRead = 0;
                while ((read = in.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                    out.write(buffer, 0, read);
                    totalRead += read;
                }
                session.fsync(out);
                Log.i(TAG, "File APK berhasil diunduh (" + totalRead + " bytes). Memverifikasi integritas SHA-256...");
            } finally {
                conn.disconnect();
            }

            String actualSha256 = toHex(digest.digest());
            if (!expectedSha256.equalsIgnoreCase(actualSha256)) {
                throw new SecurityException("Verifikasi SHA-256 APK gagal (expected=" + expectedSha256 + ", actual=" + actualSha256 + ")");
            }
            Log.i(TAG, "Verifikasi SHA-256 APK lolos. Mengirim commit session ke sistem Android...");

            Intent statusIntent = new Intent(context, PackageInstallerStatusReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags |= PendingIntent.FLAG_MUTABLE;
            }
            PendingIntent pendingIntent = PendingIntent.getBroadcast(context, sessionId, statusIntent, flags);

            MdmPolicyManager.prepareForSelfOta(context);
            try {
                session.commit(pendingIntent.getIntentSender());
                session.close();
            } catch (Exception commitEx) {
                MdmPolicyManager.restoreOtaRestrictionsIfPending(context);
                throw commitEx;
            }
            Log.i(TAG, "Session instalasi commit berhasil dikirim. Android OS sedang memasang pembaruan di latar belakang...");
        } catch (Exception e) {
            try { session.abandon(); } catch (Exception ignored) {}
            try { session.close(); } catch (Exception ignored) {}
            throw e;
        }
    }
}
