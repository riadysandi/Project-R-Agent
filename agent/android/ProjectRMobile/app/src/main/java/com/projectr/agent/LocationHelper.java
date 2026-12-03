package com.projectr.agent;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.DhcpInfo;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import androidx.core.content.ContextCompat;
import org.json.JSONObject;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.List;

public class LocationHelper {
    private static final String TAG = "LocationHelper";
    private static final long SINGLE_FIX_TIMEOUT_MS = 10_000L;
    private static final long MIN_ACTIVE_REQUEST_GAP_MS = 30_000L;

    private static volatile Location lastKnownFix = null;
    private static volatile long lastFixTime = 0L;
    private static volatile long lastSingleRequestMs = 0L;
    private static volatile LocationListener activeSingleListener = null;

    private static final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            updateCachedFix(location, "listener");
        }

        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {}

        @Override
        public void onProviderEnabled(String provider) {}

        @Override
        public void onProviderDisabled(String provider) {}
    };

    private static void updateCachedFix(Location location, String source) {
        if (location == null) return;
        lastKnownFix = location;
        lastFixTime = System.currentTimeMillis();
        Log.d(TAG, "Location updated (" + source + "): " + location.getLatitude() + ", " + location.getLongitude()
                + " (" + location.getProvider() + ", acc=" + location.getAccuracy() + "m)");
    }

    /**
     * Triggers a single on-demand location refresh if no recent fix exists,
     * avoiding continuous 30s GPS radio polling across the process lifetime.
     */
    @SuppressLint("MissingPermission")
    public static void ensureLocationUpdates(Context context) {
        if (context == null || !hasLocationPermission(context)) {
            return;
        }
        long intervalSec = Math.max(15, MdmPolicyManager.getBootConfigPrefs(context)
                .getInt(HeartbeatService.PREF_HEARTBEAT_INTERVAL_SEC, 60));
        long staleThresholdMs = Math.max(60_000L, intervalSec * 1000L);
        if (lastKnownFix != null && (System.currentTimeMillis() - lastFixTime) < staleThresholdMs) {
            return;
        }
        requestSingleFix(context.getApplicationContext(), staleThresholdMs);
    }

    @SuppressLint("MissingPermission")
    private static synchronized void requestSingleFix(Context context, long minIntervalMs) {
        long now = System.currentTimeMillis();
        long minGapMs = Math.max(MIN_ACTIVE_REQUEST_GAP_MS, minIntervalMs / 2L);
        if (now - lastSingleRequestMs < minGapMs) {
            return;
        }
        try {
            LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;

            String provider = null;
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                provider = LocationManager.GPS_PROVIDER;
            } else if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                provider = LocationManager.NETWORK_PROVIDER;
            }
            if (provider == null) return;

            lastSingleRequestMs = now;
            final String chosenProvider = provider;

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                CancellationSignal signal = new CancellationSignal();
                new Handler(Looper.getMainLooper()).postDelayed(signal::cancel, SINGLE_FIX_TIMEOUT_MS);
                lm.getCurrentLocation(
                        chosenProvider,
                        signal,
                        context.getMainExecutor(),
                        loc -> updateCachedFix(loc, "getCurrentLocation")
                );
            } else {
                stopLocationUpdates(context);
                LocationListener oneShot = new LocationListener() {
                    @Override
                    public void onLocationChanged(Location location) {
                        updateCachedFix(location, "singleUpdate");
                        stopLocationUpdates(context);
                    }

                    @Override
                    public void onStatusChanged(String p, int status, Bundle extras) {}

                    @Override
                    public void onProviderEnabled(String p) {}

                    @Override
                    public void onProviderDisabled(String p) {}
                };
                activeSingleListener = oneShot;
                lm.requestSingleUpdate(chosenProvider, oneShot, Looper.getMainLooper());
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    if (activeSingleListener == oneShot) {
                        stopLocationUpdates(context);
                    }
                }, SINGLE_FIX_TIMEOUT_MS);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed requesting single location fix: " + e.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    public static synchronized void stopLocationUpdates(Context context) {
        if (context == null) return;
        try {
            LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null) {
                try { lm.removeUpdates(locationListener); } catch (Exception ignored) {}
                if (activeSingleListener != null) {
                    try { lm.removeUpdates(activeSingleListener); } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {
        } finally {
            activeSingleListener = null;
        }
    }

    public static boolean hasLocationPermission(Context context) {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Get best available location fix (GPS first, then Network, then Passive, then cached).
     */
    @SuppressLint("MissingPermission")
    public static Location getBestLocation(Context context) {
        ensureLocationUpdates(context);

        if (!hasLocationPermission(context)) {
            return lastKnownFix;
        }

        try {
            LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return lastKnownFix;

            Location bestLocation = lastKnownFix;

            List<String> providers = lm.getAllProviders();
            for (String provider : providers) {
                try {
                    Location l = lm.getLastKnownLocation(provider);
                    if (l == null) continue;

                    if (bestLocation == null) {
                        bestLocation = l;
                    } else {
                        // Prioritize GPS over other providers
                        boolean isGps = LocationManager.GPS_PROVIDER.equalsIgnoreCase(l.getProvider());
                        boolean bestIsGps = LocationManager.GPS_PROVIDER.equalsIgnoreCase(bestLocation.getProvider());

                        if (isGps && !bestIsGps) {
                            bestLocation = l;
                        } else if (isGps == bestIsGps) {
                            // Compare freshness and accuracy
                            long timeDiff = l.getTime() - bestLocation.getTime();
                            if (timeDiff > 120000) { // More than 2 minutes newer
                                bestLocation = l;
                            } else if (timeDiff > -120000 && l.getAccuracy() < bestLocation.getAccuracy()) {
                                bestLocation = l;
                            }
                        }
                    }
                } catch (SecurityException ignored) {}
            }

            if (bestLocation != null) {
                lastKnownFix = bestLocation;
                lastFixTime = System.currentTimeMillis();
            }

            return bestLocation;
        } catch (Exception e) {
            Log.w(TAG, "Error getting best location: " + e.getMessage());
            return lastKnownFix;
        }
    }

    /**
     * Get Wi-Fi connection info (SSID, BSSID, Gateway).
     */
    @SuppressLint("MissingPermission")
    public static JSONObject getWifiAndNetworkInfo(Context context) {
        JSONObject res = new JSONObject();
        try {
            WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    String ssid = info.getSSID();
                    if (ssid != null) {
                        ssid = ssid.replace("\"", "");
                        if (!"<unknown ssid>".equalsIgnoreCase(ssid) && !ssid.isEmpty()) {
                            res.put("wifi_ssid", ssid);
                        }
                    }

                    String bssid = info.getBSSID();
                    if (bssid != null && !"02:00:00:00:00:00".equals(bssid) && !bssid.isEmpty()) {
                        res.put("wifi_bssid", bssid);
                    }
                    res.put("wifi_rssi", info.getRssi());
                }

                DhcpInfo dhcp = wm.getDhcpInfo();
                if (dhcp != null && dhcp.gateway != 0) {
                    String gatewayIp = formatIp(dhcp.gateway);
                    if (!gatewayIp.isEmpty()) {
                        res.put("default_gateway", gatewayIp);
                    }
                }
            }

            String localIp = getLocalIpAddress();
            if (!localIp.isEmpty()) {
                res.put("primary_ip", localIp);
            }
        } catch (Exception e) {
            Log.w(TAG, "Error reading wifi info: " + e.getMessage());
        }
        return res;
    }

    private static String formatIp(int ip) {
        return (ip & 0xFF) + "." +
                ((ip >> 8) & 0xFF) + "." +
                ((ip >> 16) & 0xFF) + "." +
                ((ip >> 24) & 0xFF);
    }

    public static String getLocalIpAddress() {
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface intf : interfaces) {
                if (intf.isLoopback() || !intf.isUp()) continue;
                List<InetAddress> addrs = Collections.list(intf.getInetAddresses());
                for (InetAddress addr : addrs) {
                    if (!addr.isLoopbackAddress()) {
                        String sAddr = addr.getHostAddress();
                        if (sAddr != null && sAddr.indexOf(':') < 0) { // IPv4
                            return sAddr;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    /**
     * Attach all location & network information to the heartbeat/register payload.
     */
    public static void attachLocationData(Context context, JSONObject payload) {
        try {
            // 1. Wi-Fi & Network info
            JSONObject netInfo = getWifiAndNetworkInfo(context);
            if (netInfo.has("wifi_ssid")) payload.put("wifi_ssid", netInfo.getString("wifi_ssid"));
            if (netInfo.has("wifi_bssid")) payload.put("wifi_bssid", netInfo.getString("wifi_bssid"));
            if (netInfo.has("default_gateway")) payload.put("default_gateway", netInfo.getString("default_gateway"));
            if (netInfo.has("primary_ip") && !payload.has("primary_ip")) payload.put("primary_ip", netInfo.getString("primary_ip"));

            // 2. GPS / Hardware Location
            Location loc = getBestLocation(context);
            if (loc != null) {
                payload.put("has_gps", true);
                payload.put("latitude", loc.getLatitude());
                payload.put("longitude", loc.getLongitude());
                payload.put("location_accuracy", (double) loc.getAccuracy());
                payload.put("location_provider", loc.getProvider() != null ? loc.getProvider() : "gps");
                payload.put("location_timestamp", loc.getTime());
                Log.i(TAG, "Attached GPS coordinates to payload: " + loc.getLatitude() + ", " + loc.getLongitude() + " (" + loc.getProvider() + ")");
            } else {
                payload.put("has_gps", false);
                Log.d(TAG, "No GPS fix available yet for payload");
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed attaching location data: " + e.getMessage());
        }
    }
}
