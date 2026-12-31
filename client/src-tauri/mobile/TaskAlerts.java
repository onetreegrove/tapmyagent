package com.tapmyagent.mobile;

import android.app.Activity;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import androidx.core.app.NotificationCompat;
import org.json.JSONObject;
import java.util.LinkedHashSet;
import java.util.UUID;

// No message bodies, commands, answers, titles, addresses or credentials.
final class TaskAlerts {
    private static final String PREFIX = "tap.task.";
    private final Activity host;
    private final NotificationManager manager;
    private final SharedPreferences prefs;
    private final LinkedHashSet<String> seen = new LinkedHashSet<>();
    private final LinkedHashSet<String> tracking = new LinkedHashSet<>();
    private boolean syncing;
    private JSONObject target;
    private volatile boolean visible = true;

    TaskAlerts(Activity activity) {
        host = activity;
        manager = activity.getSystemService(NotificationManager.class);
        prefs = activity.getSharedPreferences("task-alerts", Context.MODE_PRIVATE);
        receive(activity.getIntent());
    }

    synchronized void visible(boolean value) {
        visible = value;
        if (visible) sync();
    }

    synchronized void track(String profile, String token, boolean start) {
        String id = profile + "/" + token;
        if (start) tracking.add(id);
        else tracking.remove(id);
        sync();
    }

    private void sync() {
        boolean needed = false;
        for (String id : tracking) {
            if (prefs.getBoolean("enable." + id.substring(0,id.indexOf('/')),false)) {
                needed = true;
                break;
            }
        }
        Intent intent = new Intent(host,TrackingService.class);
        if (needed && !syncing && visible && manager.areNotificationsEnabled()) {
            try {
                if (Build.VERSION.SDK_INT >= 26) host.startForegroundService(intent);
                else host.startService(intent);
                syncing = true;
            } catch (RuntimeException restricted) {
                // A background start can be prohibited. Never abort a live turn.
            }
        } else if (syncing && (!needed || !manager.areNotificationsEnabled())) {
            host.stopService(intent);
            syncing = false;
        }
    }

    synchronized void receive(Intent intent) {
        if (intent == null || intent.getAction() == null || !intent.getAction().startsWith(PREFIX)) return;
        // MainActivity is exported. Only consume our own immutable, single-use
        // PendingIntents. The stored value is a random token, never thread text.
        String tag = intent.getAction();
        String token = prefs.getString(tag, null);
        if (token == null || !token.equals(intent.getStringExtra("ticket"))) return;
        prefs.edit().remove(tag).apply();
        try { target = new JSONObject(intent.getStringExtra("target")); }
        catch (Exception e) { target = null; }
    }

    synchronized String take() {
        String value = target == null ? null : target.toString();
        target = null;
        return value;
    }

    synchronized String settings(String profile, JSONObject change, boolean allowed) throws Exception {
        if (change != null) {
            boolean enable = change.getBoolean("enabled");
            if (!enable) clear(profile);
            else if (allowed) prefs.edit().putBoolean("enable."+profile,true)
                    .putBoolean("preview."+profile,change.getBoolean("preview")).apply();
        }
        sync();
        return new JSONObject().put("enabled",allowed && prefs.getBoolean("enable."+profile,false))
            .put("preview",prefs.getBoolean("preview."+profile,false)).put("allowed",allowed).toString();
    }

    synchronized void clear(String profile) {
        String prefix = PREFIX + profile + ".";
        SharedPreferences.Editor edit = prefs.edit().remove("enable."+profile).remove("preview."+profile);
        for (String key : prefs.getAll().keySet()) {
            if (key.startsWith(prefix)) { manager.cancel(key,1); edit.remove(key); }
        }
        edit.apply();
        if (target != null && profile.equals(target.optString("profile"))) target = null;
        seen.removeIf(key -> key.startsWith(prefix));
    }

    synchronized void clearAll() {
        manager.cancelAll();
        prefs.edit().clear().apply();
        tracking.clear();
        sync();
        seen.clear();
        target = null;
    }

    synchronized void post(JSONObject event, boolean allowed) throws Exception {
        String profile = event.getString("profile");
        if (!prefs.getBoolean("enable."+profile,false)) return;
        String engine = event.getString("engine");
        String kind = event.getString("kind");
        String id = engine + "/" + event.getString("thread");
        String tag = PREFIX + profile + "." + UUID.nameUUIDFromBytes(id.getBytes("UTF-8"));
        if ("clear".equals(kind)) {
            manager.cancel(tag,1);
            prefs.edit().remove(tag).apply();
            return;
        }
        String key = tag + "/" + event.getString("turn") + "/" + kind + "/" + event.optString("request");
        if (!seen.add(key)) return;
        if (seen.size() > 256) seen.remove(seen.iterator().next());
        if (visible || !allowed) return;
        String label;
        switch (kind) {
            case "input": label = "等待回答"; break;
            case "approval": label = "等待审批"; break;
            case "failed": label = "执行失败"; break;
            case "completed": label = "任务完成"; break;
            default: return;
        }
        String channel = "task." + kind;
        boolean urgent = !"completed".equals(kind);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(channel,label,
                urgent ? NotificationManager.IMPORTANCE_HIGH : NotificationManager.IMPORTANCE_DEFAULT);
            c.setLockscreenVisibility(NotificationCompat.VISIBILITY_PRIVATE);
            manager.createNotificationChannel(c);
        }
        String ticket = UUID.randomUUID().toString();
        JSONObject dest = new JSONObject().put("profile",profile).put("engine",engine)
            .put("thread",event.getString("thread")).put("turn",event.getString("turn"));
        Intent open = new Intent(host,host.getClass()).setAction(tag)
            .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("ticket",ticket).putExtra("target",dest.toString());
        PendingIntent pending = PendingIntent.getActivity(host,0,open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        int icon = android.R.drawable.stat_notify_chat;
        String hidden = "打开应用查看任务";
        boolean preview = prefs.getBoolean("preview."+profile,false);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(host,channel)
            .setSmallIcon(icon).setContentTitle("TapMyAgent")
            .setContentText(preview ? ("agy".equals(engine) ? "AGY" : "Codex") + " · " + label : hidden)
            .setAutoCancel(true).setContentIntent(pending).setTimeoutAfter(86400000L)
            .setPriority(urgent ? NotificationCompat.PRIORITY_HIGH : NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(new NotificationCompat.Builder(host,channel).setSmallIcon(icon)
                .setContentTitle("TapMyAgent").setContentText(hidden).build());
        prefs.edit().putString(tag,ticket).apply();
        manager.notify(tag,1,builder.build());
    }
}
