package com.tapmyagent.mobile;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;

// Android may replace Wi-Fi with mobile data without WebView going offline.
// Keep the callback while the activity is paused. Never report network details.
final class DefaultNetwork extends ConnectivityManager.NetworkCallback {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ConnectivityManager manager;
    private final Runnable wake;
    private Network current;
    private boolean registered;

    DefaultNetwork(Context context, Runnable wake) {
        manager = context.getSystemService(ConnectivityManager.class);
        this.wake = wake;
        try {
            current = manager.getActiveNetwork();
            manager.registerDefaultNetworkCallback(this);
            registered = true;
        } catch (RuntimeException restricted) {
            // Heartbeats and WebView visibility/online events remain available.
        }
    }

    @Override public void onAvailable(Network network) {
        main.post(() -> {
            if (!registered || network.equals(current)) return;
            current = network;
            main.removeCallbacks(wake);
            main.postDelayed(wake, 250);
        });
    }

    @Override public void onLost(Network network) {
        main.post(() -> {
            // The replacement can already be the default by now.
            if (!network.equals(current)) return;
            current = null;
            main.removeCallbacks(wake);
        });
    }

    void close() {
        if (!registered) return;
        registered = false;
        main.removeCallbacks(wake);
        try { manager.unregisterNetworkCallback(this); }
        catch (RuntimeException ignored) { }
    }
}
