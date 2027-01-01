package com.tapmyagent.mobile;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Base64;
import android.webkit.MimeTypeMap;
import androidx.activity.result.ActivityResult;
import androidx.annotation.Keep;
import app.tauri.plugin.Channel;
import app.tauri.plugin.Invoke;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;

// Only system-granted content URIs and the app's own pending downloads.
// Never accept a URI from the WebView or turn a display name into a path.
final class DeviceFiles {
    private final Activity host;
    private final ContentResolver resolver;

    DeviceFiles(Activity host) {
        this.host = host;
        resolver = host.getContentResolver();
    }

    @Keep public static final class PickArgs {
        public Channel stream;
        public int slots;
        public int budget;
    }

    private String displayName(Uri uri, String fallback) {
        try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String name = c.getString(0);
                if (name != null && !name.isEmpty() && name.length() <= 255)
                    return name.replaceAll("[\\p{Cntrl}\\u202a-\\u202e\\u2066-\\u2069]", "");
            }
        } catch (Exception ignored) {}
        return fallback;
    }

    void images(Invoke invoke, ActivityResult result) {
        if (result.getResultCode() == Activity.RESULT_CANCELED) {
            invoke.resolveObject(0);
            return;
        }
        new Thread(() -> {
            try {
                PickArgs args = invoke.parseArgs(PickArgs.class);
                Intent data = result.getData();
                if (result.getResultCode() != Activity.RESULT_OK || data == null) throw new IOException();
                LinkedHashSet<Uri> items = new LinkedHashSet<>();
                if (data.getData() != null) items.add(data.getData());
                ClipData clip = data.getClipData();
                if (clip != null) for (int i = 0; i < clip.getItemCount(); i++)
                    items.add(clip.getItemAt(i).getUri());
                if (items.isEmpty()) throw new IOException();
                if (items.size() > args.slots) {
                    invoke.resolveObject(-1);
                    return;
                }
                for (Uri uri : items) {
                    if (uri == null || !"content".equals(uri.getScheme())) throw new IOException();
                    try (InputStream in = resolver.openInputStream(uri)) {
                        if (in == null) throw new IOException();
                        // Complete blocks are divisible by three, so the WebView
                        // can join the Base64 directly without a second URI read.
                        byte[] block = new byte[192 * 1024];
                        int size = 0;
                        String mime = null;
                        while (true) {
                            int used = 0;
                            while (used < block.length) {
                                int n = in.read(block, used, block.length - used);
                                if (n < 0) break;
                                if (n == 0) throw new IOException();
                                used += n;
                            }
                            if (used == 0) break;
                            if (size == 0) {
                                mime = imageMime(block, used);
                                if (mime == null) {
                                    invoke.resolveObject(-2);
                                    return;
                                }
                                args.budget -= 13 + mime.length();
                            }
                            size += used;
                            if (size > 16 * 1024 * 1024) {
                                invoke.resolveObject(-3);
                                return;
                            }
                            args.budget -= 4 * ((used + 2) / 3);
                            if (args.budget < 0) {
                                invoke.resolveObject(-4);
                                return;
                            }
                            args.stream.sendObject(Collections.singletonMap("data",
                                Base64.encodeToString(block, 0, used, Base64.NO_WRAP)));
                            if (used < block.length) break;
                        }
                        if (size == 0) throw new IOException();
                        HashMap<String,Object> end = new HashMap<>();
                        end.put("name", displayName(uri, "图片"));
                        end.put("mime", mime);
                        end.put("size", size);
                        args.stream.sendObject(end);
                    }
                }
                invoke.resolveObject(items.size());
            } catch (Exception e) { invoke.reject("Cannot read selected image"); }
        }, "selected-images").start();
    }

    private static String imageMime(byte[] b, int size) {
        if (size < 12) return null;
        String head = new String(b, 0, 12, java.nio.charset.StandardCharsets.ISO_8859_1);
        if (head.startsWith("\u0089PNG\r\n\032\n")) return "image/png";
        if (head.startsWith("\u00ff\u00d8\u00ff")) return "image/jpeg";
        if (head.startsWith("GIF87a") || head.startsWith("GIF89a")) return "image/gif";
        if (head.startsWith("RIFF") && head.endsWith("WEBP")) return "image/webp";
        return null;
    }

    static String mime(String name) {
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if ("apk".equals(ext)) return "application/vnd.android.package-archive";
        String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return type == null ? "application/octet-stream" : type;
    }

    private String location(Uri uri, boolean download) throws IOException {
        if (download && Build.VERSION.SDK_INT >= 29) {
            try (Cursor c = resolver.query(uri, new String[]{
                    MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING},
                    null, null, null)) {
                if (c == null || !c.moveToFirst() || c.getInt(1) != 0 || c.getString(0) == null)
                    throw new IOException();
                return c.getString(0);
            }
        }
        if ("com.android.externalstorage.documents".equals(uri.getAuthority())
                && DocumentsContract.isDocumentUri(host, uri)) {
            String id = DocumentsContract.getDocumentId(uri);
            if (id.startsWith("primary:")) {
                String relative = id.substring(8);
                return "内部存储/" + relative.substring(0, relative.lastIndexOf('/') + 1);
            }
        }
        return "所选位置/";
    }

    // Never truncate an existing public file. MediaStore allocates a unique
    // name for collisions. Only delete a row that this operation created.
    void save(Invoke invoke, Uri chosen) {
        new Thread(() -> {
            Uri uri = chosen;
            boolean copied = false;
            try {
                File file = new File(invoke.getArgs().getString("path")).getCanonicalFile();
                String name = invoke.getArgs().getString("name");
                long size = invoke.getArgs().getLong("size");
                File folder = new File(host.getCacheDir(), "downloads").getCanonicalFile();
                if (!folder.equals(file.getParentFile()) || !file.isFile() || file.length() != size)
                    throw new IOException();
                if (chosen == null && Build.VERSION.SDK_INT >= 29) {
                    ContentValues row = new ContentValues();
                    row.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    row.put(MediaStore.MediaColumns.MIME_TYPE, mime(name));
                    row.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/TapMyAgent");
                    row.put(MediaStore.MediaColumns.IS_PENDING, 1);
                    uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, row);
                }
                if (uri == null || !"content".equals(uri.getScheme())) throw new IOException();
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                try (FileInputStream in = new FileInputStream(file);
                     OutputStream out = resolver.openOutputStream(uri, "wt")) {
                    if (out == null) throw new IOException();
                    transfer(in, out, digest, size);
                }
                copied = true;
                if (chosen == null && Build.VERSION.SDK_INT >= 29) {
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    if (resolver.update(uri, done, null, null) != 1) throw new IOException();
                }
                // Check the published destination, after closing the writer.
                byte[] expected = digest.digest();
                try (InputStream check = resolver.openInputStream(uri)) {
                    if (check == null) throw new IOException();
                    transfer(check, null, digest, size);
                    if (!MessageDigest.isEqual(expected, digest.digest())) throw new IOException();
                }
                String path = location(uri, chosen == null);
                String actual = displayName(uri, chosen == null ? "" : name);
                if (actual.isEmpty()) throw new IOException();
                HashMap<String,Object> receipt = new HashMap<>();
                receipt.put("path", path + actual);
                receipt.put("size", size);
                receipt.put("verified", true);
                invoke.resolveObject(receipt);
            } catch (Exception e) {
                if (chosen == null && uri != null) {
                    try { resolver.delete(uri, null, null); } catch (Exception ignored) {}
                }
                if (chosen != null && copied)
                    invoke.resolveObject(Collections.singletonMap("verified", false));
                else invoke.reject("Cannot save or verify file");
            }
        }, "project-file-save").start();
    }

    private static void transfer(InputStream in, OutputStream out, MessageDigest hash, long size)
            throws IOException {
        byte[] block = new byte[65536];
        for (int n; (n = in.read(block)) != -1;) {
            if (n == 0 || (size -= n) < 0) throw new IOException();
            if (out != null) out.write(block, 0, n);
            hash.update(block, 0, n);
        }
        if (size != 0) throw new IOException();
    }
}
