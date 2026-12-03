package com.projectr.agent;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;
import androidx.core.app.NotificationCompat;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class HeartbeatService extends Service {
    private static final String TAG = "ProjectRHeartbeat";
    private static final String CHANNEL_ID = "project_r_guardian_silent_v2";
    public static final String ACTION_SYNC_NOW = "com.projectr.agent.ACTION_SYNC_NOW";
    public static final String ACTION_WATCHDOG_WAKEUP = "com.projectr.agent.ACTION_WATCHDOG_WAKEUP";
    public static final String EXTRA_SYNC_REASON = "sync_reason";
    public static final String EXTRA_FORCE_INVENTORY = "force_inventory";
    public static final String PREF_LAST_HEARTBEAT_ATTEMPT_MS = "last_heartbeat_attempt_ms";
    public static final String PREF_LAST_HEARTBEAT_SUCCESS_MS = "last_heartbeat_success_ms";
    public static final String PREF_HEARTBEAT_INTERVAL_SEC = "heartbeat_interval_sec";
    public static final String PREF_LAST_INVENTORY_SENT_MS = "last_inventory_sent_ms";

    private static volatile boolean serviceRunning = false;
    private static volatile boolean workerLoopActive = false;
    private static final Object HEARTBEAT_LOCK = new Object();
    private static final Object SYNC_LOCK = new Object();
    private static volatile boolean immediateSyncPending = false;
    private static volatile boolean forceInventoryPending = false;
    private static volatile long lastInventorySentMs = 0L;

    private volatile boolean isRunning = false;
    private Thread workerThread;
    private final ExecutorService syncExecutor = Executors.newSingleThreadExecutor();
    private volatile int heartbeatIntervalSec = 60;
    private static volatile int inventoryIntervalSec = 3600;
    private static final long[] LOOP_FAILURE_BACKOFF_MS = new long[] {
            30_000L, 60_000L, 300_000L, 900_000L
    };

    public static boolean isServiceRunning() {
        return serviceRunning;
    }

    public static boolean isWorkerLoopActive() {
        return workerLoopActive;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        serviceRunning = true;
        createNotificationChannel();
        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Project R Guardian")
                .setContentText("Detak jantung aktif terhubung ke SecOps")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setOngoing(false)
                .setOnlyAlertOnce(true)
                .setAutoCancel(false)
                .build();
        startForeground(1337, notification);
        if (MdmPolicyManager.isUserUnlocked(this)) {
            MdmPolicyManager.syncBootMirror(this);
            LocationHelper.ensureLocationUpdates(this);
            MdmPolicyManager.applyCachedPolicies(this);
        }
        WatchdogJobService.schedulePeriodic(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        serviceRunning = true;
        RemoteRelayClient.getInstance(this).ensureConnected();
        boolean isSyncNowIntent = intent != null && ACTION_SYNC_NOW.equals(intent.getAction());
        boolean forceInv = isSyncNowIntent && intent.getBooleanExtra(EXTRA_FORCE_INVENTORY, false);
        if (!isRunning) {
            isRunning = true;
            if (forceInv) {
                wakeWorker(true);
            }
            startHeartbeatLoop();
        } else if (isSyncNowIntent) {
            wakeWorker(forceInv);
        }
        return START_STICKY;
    }

    public static void wakeWorker(boolean forceInventory) {
        synchronized (SYNC_LOCK) {
            if (forceInventory) {
                forceInventoryPending = true;
                lastInventorySentMs = 0L;
            }
            immediateSyncPending = true;
            SYNC_LOCK.notifyAll();
        }
    }

    public static void triggerImmediateSync(Context context) {
        triggerImmediateSync(context, "manual", false);
    }

    public static void triggerImmediateSync(Context context, String reason, boolean forceInventory) {
        if (context == null) return;
        wakeWorker(forceInventory);
        if (serviceRunning && workerLoopActive) {
            Log.i(TAG, "Woke HeartbeatService worker directly (reason=" + reason + ", forceInventory=" + forceInventory + ")");
            return;
        }
        try {
            Intent intent = new Intent(context, HeartbeatService.class);
            intent.setAction(ACTION_SYNC_NOW);
            intent.putExtra(EXTRA_SYNC_REASON, reason != null ? reason : "push");
            intent.putExtra(EXTRA_FORCE_INVENTORY, forceInventory);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (Exception e) {
            Log.w(TAG, "triggerImmediateSync FGS blocked/failed, scheduling watchdog fallback: " + e.getMessage());
            WatchdogJobService.scheduleRestart(context);
        }
    }

    private void startHeartbeatLoop() {
        workerLoopActive = true;
        workerThread = new Thread(() -> {
            int consecutiveFailures = 0;
            try {
                while (isRunning) {
                    boolean forceInv;
                    synchronized (SYNC_LOCK) {
                        immediateSyncPending = false;
                        forceInv = forceInventoryPending;
                        forceInventoryPending = false;
                    }

                    boolean ok = false;
                    try {
                        ok = sendHeartbeat(forceInv);
                        int cachedInterval = MdmPolicyManager.getBootConfigPrefs(this).getInt(PREF_HEARTBEAT_INTERVAL_SEC, 60);
                        if (cachedInterval >= 15 && cachedInterval <= 86400) {
                            heartbeatIntervalSec = cachedInterval;
                        }
                        if (ok) {
                            consecutiveFailures = 0;
                        } else {
                            consecutiveFailures++;
                        }
                    } catch (Exception e) {
                        consecutiveFailures++;
                        Log.w(TAG, "Heartbeat loop iteration error: " + e.getMessage());
                    }

                    if (!MdmPolicyManager.getBootConfigPrefs(this).getBoolean("is_enrolled", false)) {
                        isRunning = false;
                        break;
                    }

                    long baseSleepMs = Math.max(15, heartbeatIntervalSec) * 1000L;
                    long sleepMs = baseSleepMs;
                    if (!ok && consecutiveFailures > 0) {
                        int idx = Math.min(consecutiveFailures - 1, LOOP_FAILURE_BACKOFF_MS.length - 1);
                        sleepMs = Math.max(baseSleepMs, LOOP_FAILURE_BACKOFF_MS[idx]);
                    }

                    synchronized (SYNC_LOCK) {
                        if (!isRunning) {
                            break;
                        }
                        if (immediateSyncPending) {
                            // Debounce rapid burst sync_now signals while previous cycle was in flight
                            try {
                                SYNC_LOCK.wait(150L);
                            } catch (InterruptedException e) {
                                break;
                            }
                            continue;
                        }
                        try {
                            SYNC_LOCK.wait(sleepMs);
                        } catch (InterruptedException e) {
                            break;
                        }
                    }
                }
            } finally {
                workerLoopActive = false;
            }
        }, "HeartbeatWorker");
        workerThread.start();
    }

    public boolean sendHeartbeat() {
        return executeHeartbeatCycle(this, false);
    }

    public boolean sendHeartbeat(boolean forceInventory) {
        return executeHeartbeatCycle(this, forceInventory);
    }

    public static boolean wasRecentHeartbeatSuccess(Context context, long windowMs) {
        if (context == null) return false;
        SharedPreferences prefs = MdmPolicyManager.getBootConfigPrefs(context);
        long lastSuccess = prefs.getLong(PREF_LAST_HEARTBEAT_SUCCESS_MS, 0L);
        return lastSuccess > 0L && (System.currentTimeMillis() - lastSuccess) <= windowMs;
    }

    /**
     * Thread-safe single heartbeat execution shared between HeartbeatService and WatchdogJobService fallback.
     * Returns true if the server responded to the heartbeat request.
     */
    public static boolean executeHeartbeatCycle(Context context) {
        return executeHeartbeatCycle(context, false);
    }

    public static boolean executeHeartbeatCycle(Context context, boolean forceInventory) {
        synchronized (HEARTBEAT_LOCK) {
            boolean unlocked = MdmPolicyManager.isUserUnlocked(context);
            SharedPreferences bootPrefs = MdmPolicyManager.getBootConfigPrefs(context);
            SharedPreferences dePrefs = MdmPolicyManager.getDeviceProtectedPrefs(context);
            SharedPreferences cePrefs = unlocked ? context.getSharedPreferences(MdmPolicyManager.PREFS_NAME, Context.MODE_PRIVATE) : null;
            boolean effectiveForceInventory = forceInventory;
            synchronized (SYNC_LOCK) {
                if (forceInventoryPending) {
                    effectiveForceInventory = true;
                    forceInventoryPending = false;
                }
                if (effectiveForceInventory) {
                    lastInventorySentMs = 0L;
                }
            }
            if (effectiveForceInventory && cePrefs != null) {
                cePrefs.edit().putLong(PREF_LAST_INVENTORY_SENT_MS, 0L).apply();
            }
            try {
                boolean isEnrolled = bootPrefs.getBoolean("is_enrolled", false);
                if (!isEnrolled) return false;

                String baseUrl = bootPrefs.getString("server_url", "").trim();
                String token = bootPrefs.getString("token", NetworkHelper.DEFAULT_TOKEN).trim();
                String tag = bootPrefs.getString("asset_tag", "").trim();
                if (baseUrl.isEmpty() || token.isEmpty() || tag.isEmpty()) return false;

                long attemptMs = System.currentTimeMillis();
                dePrefs.edit().putLong(PREF_LAST_HEARTBEAT_ATTEMPT_MS, attemptMs).apply();
                if (cePrefs != null) {
                    cePrefs.edit().putLong(PREF_LAST_HEARTBEAT_ATTEMPT_MS, attemptMs).apply();
                }
                RemoteRelayClient.getInstance(context).ensureConnected();

                String previousPoliciesRaw = (cePrefs != null) ? cePrefs.getString(MdmPolicyManager.PREF_LAST_POLICIES, "") : "";
                JSONArray preEvaluations = unlocked ? MdmPolicyManager.buildEvaluations(context) : new JSONArray();
                JSONObject resp = NetworkHelper.sendHeartbeat(context, baseUrl, token, tag, preEvaluations, false, effectiveForceInventory);
                if (resp != null) {
                    WatchdogJobService.resetNetworkRetryBackoff(context);
                    long nowMs = System.currentTimeMillis();
                    dePrefs.edit().putLong(PREF_LAST_HEARTBEAT_SUCCESS_MS, nowMs).apply();
                    if (cePrefs != null) {
                        cePrefs.edit().putLong(PREF_LAST_HEARTBEAT_SUCCESS_MS, nowMs).apply();
                    }
                    if (effectiveForceInventory || lastInventorySentMs == 0L) {
                        lastInventorySentMs = nowMs;
                        if (cePrefs != null) {
                            cePrefs.edit().putLong(PREF_LAST_INVENTORY_SENT_MS, nowMs).apply();
                        }
                    }

                    int srvInterval = resp.optInt("interval", 60);
                    if (srvInterval >= 15 && srvInterval <= 86400) {
                        dePrefs.edit().putInt(PREF_HEARTBEAT_INTERVAL_SEC, srvInterval).apply();
                        if (cePrefs != null) {
                            cePrefs.edit().putInt(PREF_HEARTBEAT_INTERVAL_SEC, srvInterval).apply();
                        }
                    }
                    int srvInventoryInterval = resp.optInt("inventory_interval", inventoryIntervalSec);
                    if (srvInventoryInterval >= 15 && srvInventoryInterval <= 86400) {
                        inventoryIntervalSec = srvInventoryInterval;
                    }

                    if (!unlocked) {
                        return true;
                    }

                    // 1. Handle pending remote actions (e.g. remote_unenroll from web portal)
                    if (MdmPolicyManager.handlePendingActions(context, resp.optJSONArray("pending_actions"))) {
                        try {
                            NetworkHelper.sendHeartbeat(context, baseUrl, token, tag, null, true);
                        } catch (Exception ackEx) {
                            Log.w(TAG, "Failed sending remote_unenroll_ack heartbeat: " + ackEx.getMessage());
                        }
                        stopServiceCleanly(context);
                        return true;
                    }

                    // 2. Skip re-enforcing MDM policies if device was remotely unenrolled and has no active admin/owner
                    if (MdmPolicyManager.isMdmUnenrolledAndUnprivileged(context)) {
                        Log.d(TAG, "Perangkat dalam status remote_unenroll (aplikasi biasa); melewati penerapan kebijakan MDM.");
                        return true;
                    }

                    if (resp.has("policies")) {
                        JSONObject newPolicies = resp.getJSONObject("policies");
                        String newPoliciesRaw = newPolicies.toString();
                        JSONArray postEvaluations = MdmPolicyManager.applyAndEvaluatePolicies(context, newPolicies);

                        // Report updated compliance immediately when policy payload changed or first evaluation occurred
                        boolean policiesChanged = !newPoliciesRaw.equals(previousPoliciesRaw);
                        boolean firstEvaluation = preEvaluations.length() == 0 && postEvaluations.length() > 0;
                        if ((policiesChanged || firstEvaluation) && postEvaluations.length() > 0) {
                            try {
                                NetworkHelper.sendHeartbeat(context, baseUrl, token, tag, postEvaluations);
                            } catch (Exception evalEx) {
                                Log.w(TAG, "Follow-up evaluation heartbeat failed: " + evalEx.getMessage());
                            }
                        }
                    }

                    // Silent OTA Auto-Update Check
                    String serverVer = resp.optString("android_version", resp.optString("version", ""));
                    String apkUrl = resp.optString("apk_download_url", "");
                    if (!serverVer.isEmpty()) {
                        AutoUpdateManager.checkAndTriggerUpdate(context, baseUrl, serverVer, apkUrl);
                    }
                    return true;
                }
            } catch (Exception e) {
                Log.e(TAG, "Error sending heartbeat: " + e.getMessage(), e);
            }
            return false;
        }
    }

    public static void applyPolicies(Context context, JSONObject policies) {
        MdmPolicyManager.applyAndEvaluatePolicies(context, policies);
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Project R Guardian Service",
                    NotificationManager.IMPORTANCE_MIN
            );
            channel.setDescription("Layanan latar belakang detak jantung dan keamanan aset");
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    public static void stopServiceCleanly(Context context) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext();
        serviceRunning = false;
        workerLoopActive = false;
        try {
            WatchdogJobService.cancelAllJobs(appCtx);
            LocationHelper.stopLocationUpdates(appCtx);
            RemoteRelayClient rc = RemoteRelayClient.getInstanceIfInitialized();
            if (rc != null) {
                rc.disconnect();
            }
            AlarmManager am = (AlarmManager) appCtx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                Intent restartIntent = new Intent(appCtx, BootReceiver.class);
                restartIntent.setAction(ACTION_WATCHDOG_WAKEUP);
                PendingIntent pIntent = PendingIntent.getBroadcast(
                        appCtx,
                        1337,
                        restartIntent,
                        PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE
                );
                if (pIntent != null) {
                    am.cancel(pIntent);
                    pIntent.cancel();
                }
            }
            appCtx.stopService(new Intent(appCtx, HeartbeatService.class));
        } catch (Exception e) {
            Log.w(TAG, "stopServiceCleanly error: " + e.getMessage());
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        Log.i(TAG, "Task dihapus dari Recents; menjadwalkan pemulihan watchdog...");
        scheduleRestartWatchdog();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        serviceRunning = false;
        isRunning = false;
        workerLoopActive = false;
        LocationHelper.stopLocationUpdates(this);
        RemoteRelayClient rc = RemoteRelayClient.getInstanceIfInitialized();
        if (rc != null) {
            rc.disconnect();
        }
        synchronized (SYNC_LOCK) {
            SYNC_LOCK.notifyAll();
        }
        if (workerThread != null) {
            workerThread.interrupt();
        }
        syncExecutor.shutdownNow();
        if (MdmPolicyManager.getBootConfigPrefs(getApplicationContext()).getBoolean("is_enrolled", false)
                && !MdmPolicyManager.isMdmUnenrolledAndUnprivileged(getApplicationContext())) {
            scheduleRestartWatchdog();
        }
        super.onDestroy();
    }

    private void scheduleRestartWatchdog() {
        try {
            SharedPreferences prefs = MdmPolicyManager.getBootConfigPrefs(getApplicationContext());
            if (!prefs.getBoolean("is_enrolled", false)) {
                return;
            }

            // 1. Native JobScheduler watchdog fallback (works without SCHEDULE_EXACT_ALARM on Android 12-15)
            WatchdogJobService.schedulePeriodic(getApplicationContext());
            WatchdogJobService.scheduleRestart(getApplicationContext());

            // 2. Non-exact AlarmManager fallback using explicit internal action (never protected BOOT_COMPLETED)
            Intent restartIntent = new Intent(getApplicationContext(), BootReceiver.class);
            restartIntent.setAction(ACTION_WATCHDOG_WAKEUP);
            PendingIntent pIntent = PendingIntent.getBroadcast(
                    getApplicationContext(),
                    1337,
                    restartIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
            );
            AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                long triggerAt = System.currentTimeMillis() + 5000L;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pIntent);
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, triggerAt, pIntent);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "scheduleRestartWatchdog error: " + e.getMessage());
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
