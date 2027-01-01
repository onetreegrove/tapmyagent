package com.tapmyagent.mobile;

import android.app.Activity;
import androidx.activity.result.ActivityResult;
import app.tauri.annotation.ActivityCallback;
import java.io.FileInputStream;
import java.io.OutputStream;
import android.content.Intent;
import android.app.NotificationManager;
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
    @Permission(alias = "alerts", strings = {"android.permission.POST_NOTIFICATIONS"}),
    @Permission(alias = "lan", strings = {"android.permission.ACCESS_LOCAL_NETWORK"})
})
public final class AndroidBridge extends Plugin {
    private static final String ALIAS = "tapmyagent.gateway.v1";
    private static final String STORE = "AndroidKeyStore";
    private final Activity host;
    private final AtomicFile record;
    private final TaskAlerts alerts;
    private final AppUpdates updates;
    private WebView view;

    public AndroidBridge(Activity activity) {
        super(activity);
        host = activity;
        alerts = new TaskAlerts(activity);
        updates = new AppUpdates(activity);
        File[] downloads = new File(host.getCacheDir(), "downloads").listFiles();
        if (downloads != null) for (File f : downloads) {
            if (f.lastModified() < System.currentTimeMillis() - 3600000L) f.delete();
        }
        File[] shares = new File(host.getCacheDir(),"shared").listFiles();
        if (shares != null) for (File dir : shares) {
            File[] files = dir.listFiles();
            if (files != null) for (File f : files) f.delete();
            dir.delete();
        }
        record = new AtomicFile(new File(activity.getNoBackupFilesDir(), "gateway.v1"));
    }

    @Override
    public void load(WebView webView) {
        view = webView;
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

    @Command public void updateStatus(Invoke invoke) { updates.status(invoke); }
    @Command public void fetchUpdate(Invoke invoke) { updates.fetch(invoke); }
    @Command public void updateSettings(Invoke invoke) { updates.settings(invoke); }
    @Command public void installUpdate(Invoke invoke) { updates.install(invoke); }

    // ACTION_CREATE_DOCUMENT grants access to just the selected destination.
    // The Rust command keeps the verified private copy alive until we resolve.
    @Command public void saveFile(Invoke invoke) {
        try {
            String name = invoke.getArgs().getString("name");
            if (name.isEmpty() || name.startsWith(".") || name.contains("/") || name.contains("\\"))
                throw new IllegalArgumentException();
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, name);
            startActivityForResult(invoke, intent, "onSaveFile");
        } catch (Exception e) { invoke.reject("Cannot open file picker"); }
    }

    @ActivityCallback public void onSaveFile(Invoke invoke, ActivityResult result) {
        if (result.getResultCode() == Activity.RESULT_CANCELED) {
            invoke.resolveObject(false);
            return;
        }
        Intent data = result.getData();
        android.net.Uri uri = data == null ? null : data.getData();
        if (result.getResultCode() != Activity.RESULT_OK || uri == null ||
                !"content".equals(uri.getScheme())) {
            invoke.reject("Invalid destination");
            return;
        }
        new Thread(() -> {
            try {
                File file = new File(invoke.getArgs().getString("path")).getCanonicalFile();
                long size = invoke.getArgs().getLong("size");
                File folder = new File(host.getCacheDir(), "downloads").getCanonicalFile();
                if (!folder.equals(file.getParentFile()) || !file.isFile() || file.length() != size)
                    throw new IllegalArgumentException();
                try (FileInputStream in = new FileInputStream(file);
                     OutputStream out = host.getContentResolver().openOutputStream(uri, "wt")) {
                    if (out == null) throw new java.io.IOException();
                    byte[] buffer = new byte[65536];
                    long copied = 0;
                    for (int n; (n = in.read(buffer)) != -1;) {
                        out.write(buffer, 0, n);
                        copied += n;
                    }
                    if (copied != size) throw new java.io.IOException();
                }
                invoke.resolveObject(true);
            } catch (Exception e) { invoke.reject("Cannot save file"); }
        }, "project-file-save").start();
    }

    @Command public void shareFile(Invoke invoke) {
        try {
            String name = invoke.getArgs().getString("name");
            if (name.startsWith(".") || name.contains("/") || name.contains("\\")) throw new IllegalArgumentException();
            File base = new File(host.getCacheDir(), "shared");
            File folder = new File(base, java.util.UUID.randomUUID().toString());
            if (!folder.mkdirs()) throw new IllegalStateException();
            File file = new File(folder,name);
            view.postDelayed(() -> { file.delete(); folder.delete(); }, 600000);
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(android.util.Base64.decode(invoke.getArgs().getString("data"),android.util.Base64.NO_WRAP));
            }
            android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(host,
                host.getPackageName()+".fileprovider",file);
            Intent send = new Intent(Intent.ACTION_SEND).setType(invoke.getArgs().getString("mime"))
                .putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri("file",uri));
            host.startActivity(Intent.createChooser(send,"分享文件"));
            invoke.resolve();
        } catch (Exception e) { invoke.reject("Cannot share file"); }
    }

    @Command public void openWeb(Invoke invoke) {
        try {
            android.net.Uri page = android.net.Uri.parse(invoke.getArgs().getString("url"));
            if (!"https".equals(page.getScheme()) && !"http".equals(page.getScheme()))
                throw new IllegalArgumentException();
            host.startActivity(new Intent(Intent.ACTION_VIEW, page).addCategory(Intent.CATEGORY_BROWSABLE));
            invoke.resolve();
        } catch (Exception e) { invoke.reject("Cannot open link"); }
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
        save(invoke, record, invoke.getRawArgs(), null);
    }

    // Only Rust supplies these canonical names. Bind the ciphertext to its
    // pairing and purpose, keeping the existing gateway.v1 format unchanged.
    @Command
    public void localData(Invoke invoke) {
        try {
            String name = invoke.getArgs().getString("name");
            if (!name.matches("local-[0-9a-f-]{36}-(drafts|reading|phrases)")) throw new IllegalArgumentException();
            AtomicFile file = new AtomicFile(new File(host.getNoBackupFilesDir(), name));
            if (!invoke.getArgs().getBoolean("write")) {
                load(invoke, file, name);
            } else if (invoke.getArgs().isNull("value")) {
                file.delete();
                if (file.getBaseFile().exists()) throw new IllegalStateException();
                invoke.resolve();
            } else {
                save(invoke, file, invoke.getArgs().getJSONObject("value").toString(), name);
            }
        } catch (Exception e) {
            invoke.reject("Cannot access local data");
        }
    }

    private void save(Invoke invoke, AtomicFile file, String text, String name) {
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
            if (name != null) cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
            byte[] encrypted = cipher.doFinal(text.getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            if (iv.length != 12) throw new IllegalStateException();
            out = file.startWrite();
            out.write(iv);
            out.write(encrypted);
            file.finishWrite(out);
            invoke.resolve();
        } catch (Exception e) {
            if (out != null) file.failWrite(out);
            invoke.reject("Cannot save session");
        }
    }

    @Command
    public void loadSession(Invoke invoke) {
        load(invoke, record, null);
    }

    private void load(Invoke invoke, AtomicFile file, String name) {
        try {
            if (!file.getBaseFile().exists()) {
                invoke.resolve();
                return;
            }
            byte[] data = file.readFully();
            SecretKey key = (SecretKey) store().getKey(ALIAS, null);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, data, 0, 12));
            if (name != null) cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
            byte[] clear = cipher.doFinal(data, 12, data.length - 12);
            invoke.resolveObject(new String(clear, StandardCharsets.UTF_8));
        } catch (Exception e) {
            invoke.reject("Cannot restore session");
        }
    }

    @Command
    public void forgetSession(Invoke invoke) {
        try {
            alerts.clearAll();
            store().deleteEntry(ALIAS);
            record.delete();
            File[] leftovers = host.getNoBackupFilesDir().listFiles((dir, name) -> name.startsWith("local-"));
            if (leftovers != null) {
                for (File f : leftovers) if (!f.delete() && f.exists()) throw new IllegalStateException();
            }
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

    @Override public void onResume() { alerts.visible(true); }
    @Override public void onPause() { alerts.visible(false); }
    @Override public void onNewIntent(Intent intent) {
        alerts.receive(intent);
        if (view != null) view.post(() -> view.evaluateJavascript(
            "window.dispatchEvent(new Event('tap-task'))", null));
    }

    private boolean allowed() {
        return (Build.VERSION.SDK_INT < 33 || getPermissionState("alerts") == PermissionState.GRANTED)
            && host.getSystemService(NotificationManager.class).areNotificationsEnabled();
    }

    @Command
    public void alertSettings(Invoke invoke) {
        if (Build.VERSION.SDK_INT >= 33 && invoke.getArgs().optBoolean("enabled") && !allowed()) {
            requestPermissionForAlias("alerts", invoke, "onAlerts");
        } else onAlerts(invoke);
    }

    @PermissionCallback
    public void onAlerts(Invoke invoke) {
        try {
            invoke.resolveObject(alerts.settings(invoke.getArgs().getString("profile"),
                invoke.getArgs().has("enabled") ? invoke.getArgs() : null, allowed()));
        } catch (Exception e) { invoke.reject("Cannot change notification settings"); }
    }

    @Command public void trackTask(Invoke invoke) {
        try {
            alerts.track(invoke.getArgs().getString("profile"),invoke.getArgs().getString("token"),
                invoke.getArgs().getBoolean("start"));
            invoke.resolve();
        } catch (Exception e) { invoke.reject("Cannot update task tracking"); }
    }

    @Command public void postAlert(Invoke invoke) {
        try {
            alerts.post(invoke.getArgs(),allowed());
            invoke.resolve();
        } catch (Exception e) { invoke.reject("Cannot post notification"); }
    }

    @Command public void takeAlert(Invoke invoke) {
        String target = alerts.take();
        if (target == null) invoke.resolve();
        else invoke.resolveObject(target);
    }
}
