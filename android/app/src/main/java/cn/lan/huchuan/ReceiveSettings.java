package cn.lan.huchuan;

import android.Manifest;
import android.app.ActivityManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import java.util.function.Consumer;

/** Only public Android observations. No channel creation or notification/permission changes. */
final class ReceiveSettings {
    enum Access {
        ALLOWED("已允许"), DENIED("通知权限未允许"), OFF("应用通知已关闭"), UNKNOWN("无法读取通知状态");
        final String label;
        Access(String label) { this.label = label; }
    }
    enum Level {
        MISSING("尚未创建"), OFF("已关闭"), QUIET("低于高重要性"), HIGH("高重要性"), UNKNOWN("无法读取");
        final String label;
        Level(String label) { this.label = label; }
        boolean exists() { return this == OFF || this == QUIET || this == HIGH; }
    }

    final Access access;
    final Level alerts, service;
    final Boolean restricted, filtered;

    ReceiveSettings(Context context) {
        NotificationManager manager;
        try { manager = context.getSystemService(NotificationManager.class); }
        catch (RuntimeException unavailable) { manager = null; }
        access = access(context, manager);
        alerts = level(manager, ReceiveAlerts.CHANNEL);
        service = level(manager, LiveService.CHANNEL);
        restricted = restriction(context);
        filtered = filtering(manager);
    }

    private static Access access(Context context, NotificationManager manager) {
        try {
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) return Access.DENIED;
            if (manager != null) return manager.areNotificationsEnabled() ? Access.ALLOWED : Access.OFF;
        } catch (RuntimeException ignored) {}
        return Access.UNKNOWN;
    }

    private static Level level(NotificationManager manager, String id) {
        if (manager == null) return Level.UNKNOWN;
        try {
            NotificationChannel channel = manager.getNotificationChannel(id);
            if (channel == null) return Level.MISSING;
            int importance = channel.getImportance();
            if (importance == NotificationManager.IMPORTANCE_NONE) return Level.OFF;
            if (importance < 0) return Level.UNKNOWN;
            return importance < NotificationManager.IMPORTANCE_HIGH ? Level.QUIET : Level.HIGH;
        } catch (RuntimeException unavailable) { return Level.UNKNOWN; }
    }

    private static Boolean restriction(Context context) {
        try {
            ActivityManager manager = context.getSystemService(ActivityManager.class);
            if (manager != null) return manager.isBackgroundRestricted();
        } catch (RuntimeException ignored) {}
        return null;
    }

    private static Boolean filtering(NotificationManager manager) {
        if (manager == null) return null;
        try {
            int mode = manager.getCurrentInterruptionFilter();
            if (mode != NotificationManager.INTERRUPTION_FILTER_UNKNOWN)
                return mode != NotificationManager.INTERRUPTION_FILTER_ALL;
        } catch (RuntimeException ignored) {}
        return null;
    }

    boolean canTest() {
        return access == Access.ALLOWED && alerts != Level.OFF && alerts != Level.UNKNOWN;
    }

    String describeAlerts(boolean enabled) {
        if (!enabled) return "提醒已关闭，不影响文件接收。开启后可测试通知横幅。";
        if (access != Access.ALLOWED) return access.label + "。不影响文件接收。";
        if (alerts == Level.OFF) return "收件完成提醒渠道已关闭。后台接收和提醒是分开的。";
        if (alerts == Level.UNKNOWN) return "暂时无法读取收件提醒设置，请查看系统通知设置。";
        String detail = alerts == Level.MISSING ? "首次测试或后台收件后会创建提醒渠道。" :
                alerts == Level.QUIET ? "收件提醒重要性偏低，可能只进通知栏。请检查此渠道的横幅设置。" :
                "收件提醒为高重要性。是否显示横幅由系统决定。";
        if (Boolean.TRUE.equals(filtered)) detail += "\n系统正在过滤通知，可能不显示横幅。";
        return detail + "\n互传在前台时仅显示应用内提示。";
    }

    private static String flag(Boolean value) { return value == null ? "未知" : value ? "是" : "否"; }

    // Allow-list only. Do not copy the UI, network status, partner names, addresses or free-form exceptions.
    String diagnostic(Transfers app) {
        String history = app.backgroundDiagnostic();
        return "互传 · Android API " + Build.VERSION.SDK_INT +
                "\n后台接收：" + (app.backgroundEnabled() ? "开启" : "关闭") +
                "；服务：" + (app.live != null ? "运行中" : app.backgroundStarting() ? "启动中" : "未运行") +
                "\n系统后台限制：" + flag(restricted) + "；系统过滤通知：" + flag(filtered) +
                "\n应用通知：" + access.label + "；后台服务通知：" + service.label +
                "\n收件完成提醒：" + (app.alerts.enabled() ? "开启" : "关闭") + "；渠道：" + alerts.label +
                (history.isEmpty() ? "" : "\n" + history);
    }

    static Intent details(String pkg) {
        return new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", pkg, null));
    }

    static Intent[] destinations(String pkg, String channel) {
        Intent app = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg);
        if (channel == null) return new Intent[]{app, details(pkg)};
        Intent specific = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, pkg).putExtra(Settings.EXTRA_CHANNEL_ID, channel);
        return new Intent[]{specific, app, details(pkg)};
    }

    static boolean open(Intent[] choices, Consumer<Intent> launch) {
        for (Intent choice : choices) {
            try { launch.accept(choice); return true; }
            catch (RuntimeException unavailable) { /* ROM has no such panel, or denies access. */ }
        }
        return false;
    }
}
