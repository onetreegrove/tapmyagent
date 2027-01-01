package com.tapmyagent.mobile;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import androidx.core.content.FileProvider;
import app.tauri.plugin.Invoke;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.util.HashMap;
import javax.net.ssl.HttpsURLConnection;

// Only called by Rust. The WebView never supplies a URL, path, digest or version.
final class AppUpdates {
    private final Activity host;
    private final File cache;

    AppUpdates(Activity host) {
        this.host = host;
        cache = new File(host.getCacheDir(), "updates");
        File[] old = cache.listFiles();
        if (old != null) for (File file : old) {
            if (file.lastModified() < System.currentTimeMillis() - 3600000) file.delete();
        }
    }

    private boolean enabled() {
        return "com.tapmyagent.client".equals(host.getPackageName()) &&
            (host.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0;
    }

    @SuppressWarnings("deprecation")
    private static long code(PackageInfo info) {
        return Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
    }

    void status(Invoke invoke) {
        try {
            PackageManager pm = host.getPackageManager();
            PackageInfo self = pm.getPackageInfo(host.getPackageName(), 0);
            HashMap<String,Object> result = new HashMap<>();
            result.put("version", self.versionName);
            result.put("code", code(self));
            result.put("enabled", enabled());
            result.put("allowed", enabled() && (Build.VERSION.SDK_INT < 26 || pm.canRequestPackageInstalls()));
            invoke.resolveObject(result);
        } catch (Exception e) { invoke.reject("Update status unavailable"); }
    }

    private static void download(URL url, long limit, File file) throws Exception {
        long deadline = android.os.SystemClock.elapsedRealtime() + 120000;
        for (int hop = 0; hop <= 5; hop++) {
            String host = url.getHost();
            if (!"https".equals(url.getProtocol()) || url.getUserInfo() != null ||
                (url.getPort() != -1 && url.getPort() != 443) ||
                !(host.equals("api.github.com") || host.equals("github.com") ||
                  host.equals("release-assets.githubusercontent.com") || host.equals("objects.githubusercontent.com")))
                throw new SecurityException();
            HttpsURLConnection conn = (HttpsURLConnection)url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setConnectTimeout(12000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent","TapMyAgent-Android");
            try {
                int status = conn.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    url = new URL(url, conn.getHeaderField("Location"));
                    continue;
                }
                if (status != 200 || conn.getContentLengthLong() > limit) throw new java.io.IOException();
                try (InputStream input = conn.getInputStream(); FileOutputStream out = new FileOutputStream(file)) {
                    byte[] buffer = new byte[32768];
                    int n;
                    long total = 0;
                    while ((n = input.read(buffer)) != -1) {
                        total += n;
                        if (total > limit || android.os.SystemClock.elapsedRealtime() > deadline)
                            throw new java.io.IOException();
                        out.write(buffer,0,n);
                    }
                }
                return;
            } finally { conn.disconnect(); }
        }
        throw new java.io.IOException();
    }

    void fetch(Invoke invoke) {
        new Thread(() -> {
            File file = null;
            try {
                if (!enabled()) throw new SecurityException();
                URL url = new URL(invoke.getArgs().getString("url"));
                long limit = invoke.getArgs().getLong("limit");
                if (!cache.isDirectory() && !cache.mkdirs()) throw new java.io.IOException();
                file = File.createTempFile("release-",url.getPath().endsWith(".apk") ? ".apk" : ".json",cache);
                download(url,limit,file);
                invoke.resolveObject(file.getAbsolutePath());
            } catch (Exception e) {
                if (file != null) file.delete();
                invoke.reject("Download failed");
            }
        }, "app-update").start();
    }

    void settings(Invoke invoke) {
        try {
            if (!enabled() || Build.VERSION.SDK_INT < 26) throw new SecurityException();
            host.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + host.getPackageName())));
            invoke.resolve();
        } catch (Exception e) { invoke.reject("Cannot open settings"); }
    }

    @SuppressWarnings("deprecation")
    private static Signature signer(PackageInfo info) {
        Signature[] signers = Build.VERSION.SDK_INT >= 28 ?
            info.signingInfo.getApkContentsSigners() : info.signatures;
        if (signers == null || signers.length != 1) throw new SecurityException();
        return signers[0];
    }

    @SuppressWarnings("deprecation")
    void install(Invoke invoke) {
        new Thread(() -> {
            try {
                File file = new File(invoke.getArgs().getString("path")).getCanonicalFile();
                if (!enabled() || !cache.getCanonicalFile().equals(file.getParentFile())) throw new SecurityException();
                PackageManager pm = host.getPackageManager();
                int flags = Build.VERSION.SDK_INT >= 28 ?
                    PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
                PackageInfo installed = pm.getPackageInfo(host.getPackageName(), flags);
                PackageInfo apk = pm.getPackageArchiveInfo(file.getPath(), flags);
                if (apk == null || !host.getPackageName().equals(apk.packageName) ||
                    code(apk) <= code(installed) || code(apk) != invoke.getArgs().getLong("code") ||
                    !invoke.getArgs().getString("version").equals(apk.versionName) ||
                    (apk.applicationInfo.flags & (ApplicationInfo.FLAG_DEBUGGABLE | ApplicationInfo.FLAG_TEST_ONLY)) != 0 ||
                    !signer(apk).equals(signer(installed))) throw new SecurityException();
                Uri uri = FileProvider.getUriForFile(host,host.getPackageName()+".fileprovider",file);
                host.runOnUiThread(() -> {
                    try {
                        if (host.isFinishing() || host.isDestroyed()) throw new IllegalStateException();
                        host.startActivity(new Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri,"application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                        invoke.resolve();
                    } catch (Exception e) { invoke.reject("Cannot open installer"); }
                });
            } catch (Exception e) { invoke.reject("APK rejected"); }
        }, "verify-apk").start();
    }
}
