package com.tapmyagent.mobile;

import android.app.Activity;
import android.os.Build;
import app.tauri.PermissionState;
import app.tauri.annotation.Command;
import app.tauri.annotation.Permission;
import app.tauri.annotation.PermissionCallback;
import app.tauri.annotation.TauriPlugin;
import app.tauri.plugin.Invoke;
import app.tauri.plugin.Plugin;

// Only invoked by Rust when the user submits the gateway pairing form.
@TauriPlugin(permissions = {
    @Permission(alias = "lan", strings = {"android.permission.ACCESS_LOCAL_NETWORK"})
})
public final class LocalNetwork extends Plugin {
    public LocalNetwork(Activity activity) {
        super(activity);
    }

    @Command
    public void authorize(Invoke invoke) {
        if (Build.VERSION.SDK_INT < 37 || getPermissionState("lan") == PermissionState.GRANTED) {
            invoke.resolve();
        } else {
            requestPermissionForAlias("lan", invoke, "onDecision");
        }
    }

    @PermissionCallback
    public void onDecision(Invoke invoke) {
        if (getPermissionState("lan") == PermissionState.GRANTED) {
            invoke.resolve();
        } else {
            invoke.reject("Local network permission denied");
        }
    }
}
