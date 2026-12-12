package io.github.lengsukq.opaldesk.daemon.stream;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;

/** Read only for companion connections and explicit requests, never for media frames. */
final class CompanionDeviceStatus {
    private static final long MIN_REFRESH_MS = 5_000L;
    private static CompanionDeviceStatus latest;
    private static long latestAt;

    static synchronized CompanionDeviceStatus cached(Context context) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (latest == null || now - latestAt >= MIN_REFRESH_MS) {
            latest = read(context);
            latestAt = now;
        }
        return latest;
    }
    final int batteryPct;
    final int charging; // -1 unknown, 0 not charging, 1 charging
    final String networkType;
    final long storageFreeBytes;
    final long storageTotalBytes;

    CompanionDeviceStatus(int batteryPct, int charging, String networkType, long free, long total) {
        this.batteryPct = batteryPct >= 0 && batteryPct <= 100 ? batteryPct : -1;
        this.charging = charging == 0 || charging == 1 ? charging : -1;
        this.networkType = networkType;
        this.storageFreeBytes = free >= 0 && total >= free ? free : -1;
        this.storageTotalBytes = this.storageFreeBytes >= 0 ? total : -1;
    }

    static CompanionDeviceStatus read(Context context) {
        int battery = -1, charging = -1;
        String network = "unknown";
        long free = -1, total = -1;
        try {
            BatteryManager manager = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
            if (manager != null) {
                battery = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (Build.VERSION.SDK_INT >= 23) charging = manager.isCharging() ? 1 : 0;
            }
        } catch (RuntimeException ignored) { }
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                ConnectivityManager manager = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (manager != null) {
                    NetworkCapabilities caps = manager.getNetworkCapabilities(manager.getActiveNetwork());
                    if (caps == null) network = "unknown";
                    else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) network = "ethernet";
                    else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) network = "wifi";
                    else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) network = "cellular";
                    else if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) network = "vpn";
                    else network = "other";
                }
            }
        } catch (RuntimeException ignored) { }
        try {
            StatFs stat = new StatFs(Environment.getExternalStorageDirectory().getAbsolutePath());
            free = stat.getAvailableBytes(); total = stat.getTotalBytes();
        } catch (RuntimeException ignored) { }
        return new CompanionDeviceStatus(battery, charging, network, free, total);
    }
}
