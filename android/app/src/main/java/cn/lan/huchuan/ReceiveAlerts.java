package cn.lan.huchuan;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.UUID;

/** A real alert always belongs to saved incoming rows. A user test has its own ID and no target. */
final class ReceiveAlerts {
    static final String CHANNEL = "received_files";
    static final int ID = 42; // LiveService has its own quiet, ongoing notification (41).
    static final int TEST_ID = 43;
    private static final String ACTION = "cn.lan.huchuan.OPEN_RECEIVED";
    private static final String ENABLED = "receive_alerts";
    private static final long AGGREGATE_MS = 1000, GAP_MS = 8000;
    private static final int MAX_ROWS = 500;
    private final Transfers app;
    private final LinkedHashSet<Long> seen = new LinkedHashSet<>();
    private Batch background, foreground, handoff;
    private boolean scheduled, hintPending;
    private final Runnable publish = this::publishBatch;
    private final Runnable hint = this::deliverHint;
    private final Runnable test = this::submitTest;
    private boolean testPending;
    private String testStatus = "";

    ReceiveAlerts(Transfers app) { this.app = app; }

    private static final class Batch {
        final String token = UUID.randomUUID().toString();
        final ArrayDeque<Long> rows = new ArrayDeque<>();
        long last;
        int count;
        boolean posted;
        void add(long id, long now) {
            if (rows.size() == MAX_ROWS) rows.removeFirst();
            rows.addLast(id);
            count++;
            last = now;
        }
        long[] snapshot() {
            long[] result = new long[rows.size()];
            int i = 0;
            for (long id : rows) result[i++] = id;
            return result;
        }
    }

    boolean enabled() {
        return app.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(ENABLED, false);
    }

    void setEnabled(boolean enabled) {
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply();
        if (!enabled) {
            cancelTest();
            testStatus = "";
            try { app.getSystemService(NotificationManager.class).cancel(TEST_ID); }
            catch (RuntimeException ignored) {}
            handoff = null;
            stopBatch();
            clearTarget();
        }
    }

    // Reads policy only. The settings UI exclusively owns the permission request.
    boolean canNotify() {
        try {
            if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) return false;
            NotificationManager manager = app.getSystemService(NotificationManager.class);
            if (manager == null || !manager.areNotificationsEnabled()) return false;
            NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
            return channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
        } catch (RuntimeException unavailable) { return false; }
    }

    private static void ensureChannel(NotificationManager manager) {
        // Never replace a user's existing channel or increase its importance.
        if (manager.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL, "收件完成提醒",
                NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("后台收到文件后提醒，点按查看本批收件");
        channel.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        manager.createNotificationChannel(channel);
    }

    boolean testPending() { return testPending; }
    String testStatus() { return testStatus; }

    // User action only. Survives leaving the settings screen, not a process restart.
    void startTest() {
        if (testPending) return;
        if (!enabled() || !canNotify()) {
            testStatus = "请先开启收件完成提醒，并允许系统通知。";
        } else {
            testPending = app.main.postDelayed(test, 3000);
            testStatus = testPending ? "3 秒后测试，请保持屏幕解锁，切换到其他应用。" : "测试未启动，请重试。";
        }
        app.render();
    }

    void cancelTest() {
        if (!testPending) return;
        app.main.removeCallbacks(test);
        testPending = false;
        testStatus = "已取消测试提醒。";
        app.render();
    }

    private void submitTest() {
        if (!testPending) return;
        testPending = false;
        if (!enabled() || !canNotify()) {
            testStatus = "测试未发送，请检查收件提醒和系统通知设置。";
        } else {
            try {
                NotificationManager manager = app.getSystemService(NotificationManager.class);
                ensureChannel(manager);
                Notification notice = new Notification.Builder(app, CHANNEL)
                        .setSmallIcon(android.R.drawable.stat_sys_download_done)
                        .setContentTitle("互传 · 测试提醒")
                        .setContentText("仅用于测试通知显示，没有接收文件。")
                        .setVisibility(Notification.VISIBILITY_PRIVATE).setTimeoutAfter(60000).build();
                manager.notify(TEST_ID, notice);
                testStatus = "测试提醒已提交，请查看通知栏和横幅。";
            } catch (RuntimeException unavailable) {
                testStatus = "测试提交失败，请检查系统通知设置。";
            }
        }
        app.render();
    }

    // Called after a successful insert, not on retries of the network acknowledgement.
    void received(long historyId) {
        if (historyId <= 0) return;
        if (Looper.myLooper() != app.main.getLooper()) {
            app.main.post(() -> received(historyId));
            return;
        }
        if (!seen.add(historyId)) return;
        if (seen.size() > 1024) seen.remove(seen.iterator().next());
        long now = SystemClock.elapsedRealtime();
        if (visible()) {
            takePendingBatch();
            if (foreground == null || (!hintPending && now - foreground.last >= GAP_MS)) foreground = new Batch();
            foreground.add(historyId, now);
            // onPause precedes onStop. Keep only unseen arrivals eligible for a hand-off:
            // foreground can also contain previously shown rows from the same 8 s batch.
            if (handoff == null && enabled() && canNotify()) handoff = new Batch();
            if (handoff != null && handoff != foreground) handoff.add(historyId, now);
            if (!hintPending) {
                hintPending = true;
                app.main.postDelayed(hint, 150);
            }
            return;
        }
        if (!enabled() || !canNotify()) return;
        if (background == null || now - background.last >= GAP_MS) background = new Batch();
        background.add(historyId, now);
        schedulePublish();
    }

    private void schedulePublish() {
        // A fixed first deadline, not a trailing debounce: a large batch cannot starve the first alert.
        if (!scheduled) {
            scheduled = true;
            app.main.postDelayed(publish, AGGREGATE_MS);
        }
    }

    private boolean visible() { return app.screen != null || MainActivity.isAppVisible(); }

    // Only after the last Activity stops, not on focus changes, scanning, or split-screen pauses.
    void appHidden() {
        if (visible() || !hintPending || handoff == null) return;
        Batch pending = handoff;
        handoff = null;
        if (!enabled() || !canNotify()) return;
        app.main.removeCallbacks(hint);
        hintPending = false;
        foreground = null;
        if (background == null || pending.last - background.last >= GAP_MS) {
            background = pending;
        } else {
            // Keep the token and silent-update policy of an already posted batch.
            for (long id : pending.rows) background.add(id, pending.last);
            background.count += pending.count - pending.rows.size();
        }
        schedulePublish();
    }

    void resume(MainActivity screen) {
        if (app.screen != screen) return;
        takePendingBatch();
        deliverHint();
    }

    private void takePendingBatch() {
        if (!scheduled || background == null) return;
        foreground = background;
        handoff = background;
        hintPending = true;
        stopBatch();
        app.main.removeCallbacks(hint);
        app.main.post(hint);
    }

    private void deliverHint() {
        MainActivity screen = app.screen;
        if (!hintPending || foreground == null || screen == null ||
                screen.isFinishing() || screen.isDestroyed()) return;
        hintPending = false;
        handoff = null;
        screen.showReceived(foreground.snapshot());
    }

    private void stopBatch() {
        app.main.removeCallbacks(publish);
        scheduled = false;
        background = null;
    }

    private void publishBatch() {
        if (background == null || !scheduled) return;
        if (visible()) { takePendingBatch(); return; }
        scheduled = false;
        if (!enabled() || !canNotify()) { background = null; return; }
        Batch batch = background;
        try {
            NotificationManager manager = app.getSystemService(NotificationManager.class);
            if (batch.posted) {
                // A dismissed banner must not ring again for each remaining file.
                boolean active = false;
                for (StatusBarNotification notice : manager.getActiveNotifications()) {
                    if (notice.getId() == ID && notice.getTag() == null) { active = true; break; }
                }
                if (!active) return;
            } else {
                ensureChannel(manager);
            }
            Intent open = new Intent(app, MainActivity.class).setAction(ACTION)
                    .setIdentifier(batch.token).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent tap = PendingIntent.getActivity(app, ID, open,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
            Notification locked = new Notification.Builder(app, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("互传有新文件").setVisibility(Notification.VISIBILITY_PUBLIC).build();
            Notification alert = new Notification.Builder(app, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("已收到 " + batch.count + " 个文件")
                    .setContentText(batch.count > MAX_ROWS ? "点此查看最近 500 个，完整记录见历史文件" : "点此查看本批收件")
                    .setVisibility(Notification.VISIBILITY_PRIVATE).setPublicVersion(locked)
                    .setContentIntent(tap).setAutoCancel(true).setOnlyAlertOnce(batch.posted).build();
            StringBuilder ids = new StringBuilder();
            for (long id : batch.rows) {
                if (ids.length() != 0) ids.append(',');
                ids.append(id);
            }
            // One private click target survives process recreation. No filename, URI, or peer in the intent.
            target().edit().putString("token", batch.token).putString("rows", ids.toString()).apply();
            manager.notify(ID, alert);
            batch.posted = true;
        } catch (RuntimeException unavailable) {
            // System policy can change between checking and posting. Receiving already succeeded.
        }
    }

    private SharedPreferences target() {
        return app.getSharedPreferences("received_notification_target", Context.MODE_PRIVATE);
    }

    private void clearTarget() {
        target().edit().clear().apply();
        try { app.getSystemService(NotificationManager.class).cancel(ID); }
        catch (RuntimeException unavailable) { /* Never change the foreground service. */ }
    }

    static boolean isOpen(Intent intent) {
        return intent != null && ACTION.equals(intent.getAction());
    }

    // The exported Activity may receive arbitrary intents. Never trust caller-supplied row IDs or URIs.
    long[] consume(Intent intent) {
        if (!isOpen(intent) || !enabled()) return new long[0];
        String token = intent.getIdentifier();
        SharedPreferences stored = target();
        if (token == null || !token.equals(stored.getString("token", null))) return new long[0];
        String ids = stored.getString("rows", "");
        clearTarget();
        if (background != null && token.equals(background.token)) {
            long[] current = background.snapshot();
            stopBatch();
            return current;
        }
        if (ids.isEmpty() || ids.length() > MAX_ROWS * 21) return new long[0];
        String[] values = ids.split(",");
        if (values.length > MAX_ROWS) return new long[0];
        long[] result = new long[values.length];
        try {
            for (int i = 0; i < values.length; i++) {
                result[i] = Long.parseLong(values[i]);
                if (result[i] <= 0) return new long[0];
            }
        } catch (NumberFormatException invalid) { return new long[0]; }
        return result;
    }
}
