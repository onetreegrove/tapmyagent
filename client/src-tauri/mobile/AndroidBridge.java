package com.tapmyagent.mobile;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.PersistableBundle;
import android.view.View;
import android.webkit.WebView;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import app.tauri.PermissionState;
import app.tauri.annotation.Command;
import app.tauri.annotation.Permission;
import app.tauri.annotation.PermissionCallback;
import app.tauri.annotation.TauriPlugin;
import app.tauri.plugin.Invoke;
import app.tauri.plugin.Plugin;

// Rust-only plugin. No WebView capability grants access to these commands.
@TauriPlugin(permissions = {
    @Permission(alias = "lan", strings = {"android.permission.ACCESS_LOCAL_NETWORK"})
})
public final class AndroidBridge extends Plugin {
    private static final String ALIAS = "tapmyagent.gateway.v1";
    private static final String STORE = "AndroidKeyStore";
    private final Activity host;
    private final AtomicFile record;

    public AndroidBridge(Activity activity) {
        super(activity);
        host = activity;
        record = new AtomicFile(new File(activity.getNoBackupFilesDir(), "gateway.v1"));
    }

    @Override
    public void load(WebView webView) {
        // Edge-to-edge WebViews may not report the keyboard via visualViewport.
        webView.post(() -> {
            View content = host.findViewById(android.R.id.content);
            ViewCompat.setOnApplyWindowInsetsListener(content, (view, window) -> {
                Insets bars = window.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout() | WindowInsetsCompat.Type.ime());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsetsCompat.CONSUMED;
            });
            ViewCompat.requestApplyInsets(content);
        });
    }

    @Command
    public void copyCode(Invoke invoke) {
        try {
            String text = invoke.getArgs().getString("text");
            ClipData clip = ClipData.newPlainText("TapMyAgent", text);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
            host.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
            invoke.resolve();
        } catch (Exception e) {
            invoke.reject("Cannot copy code");
        }
    }

    private KeyStore store() throws Exception {
        KeyStore keys = KeyStore.getInstance(STORE);
        keys.load(null);
        return keys;
    }

    @Command
    public void saveSession(Invoke invoke) {
        FileOutputStream out = null;
        try {
            SecretKey key = (SecretKey) store().getKey(ALIAS, null);
            if (key == null) {
                KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
                generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build());
                key = generator.generateKey();
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] encrypted = cipher.doFinal(invoke.getRawArgs().getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            if (iv.length != 12) throw new IllegalStateException();
            out = record.startWrite();
            out.write(iv);
            out.write(encrypted);
            record.finishWrite(out);
            invoke.resolve();
        } catch (Exception e) {
            if (out != null) record.failWrite(out);
            invoke.reject("Cannot save session");
        }
    }

    @Command
    public void loadSession(Invoke invoke) {
        try {
            if (!record.getBaseFile().exists()) {
                invoke.resolve();
                return;
            }
            byte[] data = record.readFully();
            SecretKey key = (SecretKey) store().getKey(ALIAS, null);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, data, 0, 12));
            byte[] clear = cipher.doFinal(data, 12, data.length - 12);
            invoke.resolveObject(new String(clear, StandardCharsets.UTF_8));
        } catch (Exception e) {
            invoke.reject("Cannot restore session");
        }
    }

    @Command
    public void forgetSession(Invoke invoke) {
        try {
            store().deleteEntry(ALIAS);
            record.delete();
            if (record.getBaseFile().exists()) throw new IllegalStateException();
            invoke.resolve();
        } catch (Exception e) {
            invoke.reject("Cannot remove session");
        }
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
