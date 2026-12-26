package cn.lan.huchuan;

import android.Manifest;
import android.app.AlertDialog;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.text.InputType;
import android.text.TextUtils;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import static cn.lan.huchuan.MainActivity.*;

/** Presentation only. Discovery, pairing and retries remain owned by Transfers. */
final class ConnectionSettingsUi {
    private static final int ERROR = 0xffa53624;
    private final MainActivity ui;
    private final Transfers app;
    private TextView heading, backgroundState, lastBackgroundEvent, pinLabel, helpState, testState;
    TextView alertState;
    private Button detected, manualButton, scan, serviceSettings;
    Button notificationSettings, testAlert, copyDiagnostic, appDetails;
    private LinearLayout manualPanel, forgetBlock;
    private Switch allowBackground;
    Switch completionAlerts;
    private Lan shown;
    private String candidate = "";

    ConnectionSettingsUi(MainActivity ui) {
        this.ui = ui;
        app = ui.app;
    }

    private LinearLayout card() {
        LinearLayout box = ui.column(ui.settings);
        box.setBackground(ui.shape(WHITE, 16));
        int inset = ui.compact() ? 12 : 16;
        ui.pad(box, inset, 12);
        if (ui.settings.getChildCount() > 1) ui.gap(box, 12);
        return box;
    }

    private TextView title(LinearLayout box, String value) {
        TextView t = ui.label(box, value, 18);
        ui.bold(t);
        t.setAccessibilityHeading(true);
        return t;
    }

    private TextView hint(LinearLayout box, String value) {
        TextView t = ui.label(box, value, 14);
        t.setTextColor(MUTED);
        return t;
    }

    private Switch toggle(LinearLayout box, String label) {
        Switch control = new Switch(ui);
        control.setText(label);
        control.setTextColor(INK);
        control.setTextSize(16);
        control.setSingleLine(false);
        control.setSwitchPadding(ui.dp(12));
        control.setMinimumHeight(ui.dp(48));
        control.setSaveEnabled(false);
        box.addView(control, -1, -2);
        return control;
    }

    private LinearLayout actions(LinearLayout parent) {
        return ui.compact() ? ui.column(parent) : ui.row(parent);
    }

    private void arrange(LinearLayout parent, Button first, Button second) {
        if (parent.getOrientation() == LinearLayout.VERTICAL) {
            ui.gap(second, 8);
        } else {
            ui.flex(first);
            ui.flex(second);
            ((LinearLayout.LayoutParams) second.getLayoutParams()).setMarginStart(ui.dp(8));
        }
    }

    void build() {
        LinearLayout current = card();
        heading = title(current, "当前连接");
        ui.connection = ui.label(current, "", 15);
        ui.connection.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.device = hint(current, "");
        ui.device.setTextIsSelectable(true);
        ui.tools = actions(current);
        ui.gap(ui.tools, 8);
        Button options = ui.action(ui.tools, "接收选项", this::receiveOptions);
        Button leave = ui.action(ui.tools, "断开连接", () -> {
            if (shown != null && shown == app.session) app.leave();
        });
        ui.tint(leave, BG, INK);
        arrange(ui.tools, options, leave);

        ui.pair = ui.column(current);
        ui.gap(ui.pair, 8);
        LinearLayout connect = actions(ui.pair);
        scan = ui.action(connect, "扫码连接", ui::scan);
        manualButton = ui.action(connect, "手动连接", () -> {
            if (manualPanel.getVisibility() == View.VISIBLE) {
                showManual(false);
            } else manual();
        });
        arrange(connect, scan, manualButton);
        ui.find = ui.action(ui.pair, "查找局域网电脑", app::search);
        ui.gap(ui.find, 8);
        detected = ui.action(ui.pair, "", this::useCandidate);
        detected.setVisibility(View.GONE);
        ui.gap(detected, 4);
        manualPanel = ui.column(ui.pair);
        ui.gap(manualPanel, 8);
        TextView addressLabel = ui.label(manualPanel, "电脑地址和端口", 14);
        ui.address = ui.input(manualPanel, "如 192.168.1.8:52879");
        labelField(addressLabel, ui.address);
        ui.address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ui.address.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        ui.address.setText(ui.getPreferences(Context.MODE_PRIVATE).getString("address", ""));
        pinLabel = ui.label(manualPanel, "六位配对码", 14);
        ui.gap(pinLabel, 8);
        ui.pin = ui.input(manualPanel, "输入电脑上显示的配对码");
        labelField(pinLabel, ui.pin);
        ui.pin.setInputType(InputType.TYPE_CLASS_NUMBER);
        ui.pin.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        ui.pin.setImeOptions(EditorInfo.IME_ACTION_DONE);
        ui.pin.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            manualConnect();
            return true;
        });
        Button submit = ui.action(manualPanel, "按地址连接", this::manualConnect);
        ui.gap(submit, 12);
        ui.tint(submit, BLUE, WHITE);
        showManual(false);

        LinearLayout receive = card();
        title(receive, "接收文件");
        TextView path = ui.label(receive, "保存到 下载 / 互传", 14);
        path.setTextColor(MUTED);
        LinearLayout folders = actions(receive);
        Button inbox = ui.action(folders, "打开收件夹", () -> ui.openReceivedLocation(false));
        Button downloads = ui.action(folders, "系统下载", ui::downloads);
        arrange(folders, inbox, downloads);
        allowBackground = toggle(receive, "允许后台接收");
        ui.gap(allowBackground, 8);
        allowBackground.setOnCheckedChangeListener((v, enabled) -> {
            if (enabled == app.backgroundEnabled()) return;
            app.setBackground(enabled);
            ui.render();
        });
        ui.background = allowBackground;
        backgroundState = hint(receive, "");
        lastBackgroundEvent = hint(receive, "");
        lastBackgroundEvent.setVisibility(View.GONE);
        lastBackgroundEvent.setTextIsSelectable(true);
        serviceSettings = ui.action(receive, "后台状态通知设置", () -> openNotificationSettings(true));
        serviceSettings.setVisibility(View.GONE);
        completionAlerts = toggle(receive, "收件完成提醒");
        ui.gap(completionAlerts, 8);
        completionAlerts.setOnCheckedChangeListener((v, enabled) -> {
            if (enabled != app.alerts.enabled()) changeAlerts(enabled);
        });
        alertState = hint(receive, "");
        alertState.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        testState = hint(receive, "");
        testState.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        testAlert = ui.action(receive, "测试收件提醒", () -> {
            if (app.alerts.testPending()) app.alerts.cancelTest();
            else app.alerts.startTest();
            renderAlerts();
        });
        notificationSettings = ui.action(receive, "应用通知设置", () -> openNotificationSettings(false));
        ui.gap(notificationSettings, 6);

        LinearLayout help = card();
        title(help, "后台排查");
        helpState = hint(help, "");
        LinearLayout shortcuts = actions(help);
        appDetails = ui.action(shortcuts, "应用详情", () -> {
            if (!ReceiveSettings.open(new android.content.Intent[]{ReceiveSettings.details(ui.getPackageName())}, ui::startActivity))
                ui.toast("请在手机设置中查找互传的应用详情");
        });
        copyDiagnostic = ui.action(shortcuts, "复制诊断", () -> ui.copy(new ReceiveSettings(ui).diagnostic(app)));
        arrange(shortcuts, appDetails, copyDiagnostic);
        hint(help, "只复制系统和接收状态、事件时间，不含地址、设备名或文件内容。");

        forgetBlock = card();
        ui.forget = ui.action(forgetBlock, "忘记已配对的电脑", this::confirmForget);
        ui.tint(ui.forget, WHITE, ERROR);
        hint(forgetBlock, "仅移除配对，不删除历史记录或已保存的文件。");

        TextView footer = hint(ui.settings, versionName() + "  ·  HTTP 未加密，请仅在可信局域网使用。");
        ui.gap(footer, 12);
    }

    // Reuse the previous version's request marker: upgrading must not prompt again.
    private boolean mayAskForNotifications() {
        try {
            return Build.VERSION.SDK_INT >= 33 &&
                ui.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
                !ui.getPreferences(Context.MODE_PRIVATE).getBoolean("notificationAsked", false) &&
                !ui.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS);
        } catch (RuntimeException unavailable) { return false; }
    }

    private void changeAlerts(boolean enable) {
        if (!enable || !mayAskForNotifications()) {
            app.alerts.setEnabled(enable);
            renderAlerts();
            return;
        }
        // Keep the saved choice unchanged if the user backs out of the explanation.
        completionAlerts.setChecked(false);
        new AlertDialog.Builder(ui).setTitle("开启收件完成提醒？")
            .setMessage("在后台收到并保存文件时，互传会发出通知，不显示文件名。下一步请允许通知，不允许也能接收文件。")
            .setNegativeButton("暂不开启", null)
            .setPositiveButton("继续", (dialog, which) -> {
                if (ui.isFinishing() || ui.isDestroyed()) return;
                app.alerts.setEnabled(true);
                if (mayAskForNotifications()) {
                    ui.getPreferences(Context.MODE_PRIVATE).edit().putBoolean("notificationAsked", true).apply();
                    try {
                        ui.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 11);
                    } catch (RuntimeException e) {
                        ui.toast("请在系统设置中允许互传发送通知");
                    }
                }
                renderAlerts();
            }).show();
    }

    void renderAlerts() {
        ReceiveSettings state = new ReceiveSettings(ui);
        boolean enabled = app.alerts.enabled();
        boolean pending = app.alerts.testPending();
        boolean canTest = enabled && state.canTest();
        completionAlerts.setChecked(enabled);
        text(alertState, state.describeAlerts(enabled));
        int color = enabled && !canTest ? ERROR : MUTED;
        if (alertState.getCurrentTextColor() != color) alertState.setTextColor(color);

        text(testAlert, pending ? "取消测试" : "测试收件提醒");
        testAlert.setEnabled(pending || canTest);
        testAlert.setVisibility(pending || canTest ? View.VISIBLE : View.GONE);
        String result = app.alerts.testStatus();
        text(testState, TextUtils.isEmpty(result) ? "不用连接电脑。点测试后保持解锁，3 秒内切换到其他应用。" : result);
        testState.setVisibility(pending || canTest ? View.VISIBLE : View.GONE);

        boolean allowed = state.access == ReceiveSettings.Access.ALLOWED;
        text(notificationSettings, allowed && state.alerts.exists() ? "收件提醒渠道设置" : "应用通知设置");
        notificationSettings.setVisibility(enabled ? View.VISIBLE : View.GONE);
        boolean serviceBlocked = allowed && state.service == ReceiveSettings.Level.OFF;
        serviceSettings.setVisibility(serviceBlocked && app.backgroundEnabled() ? View.VISIBLE : View.GONE);
        String help = Boolean.TRUE.equals(state.restricted) ?
            "系统已限制互传在后台运行。可在应用详情中查看后台活动和省电设置。" :
            "锁屏后常断开？可到应用详情查看后台活动和省电设置。不同系统的选项可能不同。";
        if (serviceBlocked && app.backgroundEnabled())
            help = "后台状态通知已关闭，不代表接收服务停止。\n" + help;
        text(helpState, help);
    }

    private void openNotificationSettings(boolean service) {
        ReceiveSettings current = new ReceiveSettings(ui);
        ReceiveSettings.Level level = service ? current.service : current.alerts;
        String channel = current.access == ReceiveSettings.Access.ALLOWED && level.exists()
                ? (service ? LiveService.CHANNEL : ReceiveAlerts.CHANNEL) : null;
        if (!ReceiveSettings.open(ReceiveSettings.destinations(ui.getPackageName(), channel), ui::startActivity))
            ui.toast("请在手机设置中查找互传的通知设置");
    }

    private void labelField(TextView label, EditText field) {
        field.setId(View.generateViewId());
        field.setSaveEnabled(false);
        label.setLabelFor(field.getId());
    }

    private String versionName() {
        try {
            String version = ui.getPackageManager().getPackageInfo(ui.getPackageName(), 0).versionName;
            return TextUtils.isEmpty(version) ? "互传" : "互传 " + version;
        } catch (PackageManager.NameNotFoundException ignored) {
            return "互传";
        }
    }

    private void leaveInput() {
        if (!ui.address.hasFocus() && !ui.pin.hasFocus()) return;
        ui.root.requestFocus();
        ui.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(ui.root.getWindowToken(), 0);
    }

    private void showManual(boolean show) {
        if (!show) leaveInput();
        manualPanel.setVisibility(show ? View.VISIBLE : View.GONE);
        manualButton.setText(show ? "收起输入" : "手动连接");
        if (!show) ui.pin.setText("");
    }

    void manual() {
        if (ui.page != 2) ui.navigate(2);
        if (app.session != null) {
            ui.toast("请先断开当前电脑，再连接其他电脑");
            return;
        }
        showManual(true);
        focus(ui.address);
    }

    private void focus(EditText field) {
        field.requestFocus();
        field.setSelection(field.length());
        field.post(() -> {
            if (ui.page != 2 || !field.hasFocus() || !field.isShown()) return;
            int y = ui.pair.getTop() + manualPanel.getTop() + field.getTop() - ui.dp(48);
            ui.settingsScroll.smoothScrollTo(0, Math.max(0, y));
            ui.getSystemService(InputMethodManager.class).showSoftInput(field, InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private void useCandidate() {
        // Only use the one address that was actually shown; never replace a draft on a poll.
        if (candidate.isEmpty() || app.session != null) return;
        if (!candidate.equals(app.nearby) || app.paused) {
            ui.toast("发现的地址已变化，请重新查找");
            return;
        }
        showManual(true);
        ui.address.setText(candidate);
        ui.pin.setText("");
        focus(ui.pin);
    }

    private void manualConnect() {
        if (app.session != null) return;
        String host = ui.address.getText().toString().trim();
        if (host.isEmpty()) {
            ui.address.setError("请输入电脑端显示的地址和端口");
            ui.address.requestFocus();
            return;
        }
        String pin = ui.pin.getText().toString();
        if (pin.isEmpty() && app.remembered) {
            app.tryAddress(host);
        } else if (!pin.matches("[0-9]{6}")) {
            ui.pin.setError("请输入电脑上显示的六位配对码");
            ui.pin.requestFocus();
            return;
        } else app.connect(host, pin);
        leaveInput();
        ui.settingsScroll.smoothScrollTo(0, 0);
    }

    private void receiveOptions() {
        Lan target = shown;
        if (target == null || app.session != target || target.control.stopped()) return;
        // No failure count is published by Transfers. Do not infer one from a transient message.
        new AlertDialog.Builder(ui).setTitle("接收选项")
            .setMessage("如果文件接收失败，请检查手机空间和网络，确认电脑仍在分享这些文件后再重试。")
            .setNegativeButton("关闭", null)
            .setPositiveButton("重试接收", (d, w) -> {
                if (app.session == target && !target.control.stopped()) app.retry();
                else ui.toast("连接已变化，请核对当前电脑");
            }).show();
    }

    private void confirmForget() {
        Lan target = app.session;
        if (!app.remembered) return;
        AlertDialog dialog = new AlertDialog.Builder(ui).setTitle("忘记这台电脑？")
            .setMessage("将断开连接并移除本机配对记录，下次连接需重新配对。历史记录和已保存的文件不会删除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("忘记电脑", (d, w) -> {
                if (!app.remembered || app.session != target) {
                    ui.toast("连接已变化，请重新确认");
                    return;
                }
                ui.getPreferences(Context.MODE_PRIVATE).edit().remove("address").apply();
                ui.address.setText("");
                showManual(false);
                app.forget();
            }).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(ERROR);
    }

    private static void text(TextView label, String value) {
        if (!TextUtils.equals(value, label.getText())) label.setText(value);
    }

    void render(Lan target) {
        boolean paired = target != null;
        boolean stopping = paired && target.control.stopped();
        boolean remembered = app.remembered;
        boolean paused = app.paused;
        String state = stopping ? "正在断开" : paired ? "当前电脑" :
            remembered ? (paused ? "自动重连已暂停" : "等待自动重连") : "未连接电脑";
        text(heading, state);
        text(ui.connection, app.status);
        String last = app.prefs.getString("last", "");
        String endpoint = paired ? target.base : remembered && !last.isEmpty() ? "上次地址：" + last : "";
        text(ui.device, endpoint);
        ui.device.setVisibility(endpoint.isEmpty() ? View.GONE : View.VISIBLE);
        ui.tools.setVisibility(paired && !stopping ? View.VISIBLE : View.GONE);
        ui.pair.setVisibility(paired ? View.GONE : View.VISIBLE);
        if (target != null && target != shown) {
            showManual(false);
            ui.address.setText(target.base);
            ui.getPreferences(Context.MODE_PRIVATE).edit().putString("address", target.base).apply();
        }
        shown = target;
        if (!Boolean.valueOf(remembered).equals(ui.find.getTag())) {
            ui.find.setTag(remembered);
            ui.tint(ui.find, remembered ? BLUE : WHITE, remembered ? WHITE : BLUE);
            ui.tint(scan, remembered ? PALE : BLUE, remembered ? BLUE : WHITE);
        }
        text(ui.find, remembered ? (paused ? "恢复自动重连" : "立即重连") : "查找局域网电脑");
        text(pinLabel, remembered ? "六位配对码（已配对可留空）" : "六位配对码");
        String nearby = app.nearby;
        String next = !paired && !paused && !remembered && !nearby.isEmpty() ? nearby : "";
        if (!next.equals(candidate)) {
            candidate = next;
            text(detected, next.isEmpty() ? "" : "发现电脑，核对后点此填入\n" + next);
            detected.setVisibility(next.isEmpty() ? View.GONE : View.VISIBLE);
        }
        allowBackground.setChecked(app.backgroundEnabled());
        text(backgroundState, app.backgroundStatus());
        String diagnostic = app.backgroundDiagnostic();
        text(lastBackgroundEvent, diagnostic);
        lastBackgroundEvent.setVisibility(diagnostic.isEmpty() ? View.GONE : View.VISIBLE);
        if (ui.page == 2) renderAlerts();
        forgetBlock.setVisibility(remembered ? View.VISIBLE : View.GONE);
        ui.forget.setVisibility(remembered ? View.VISIBLE : View.GONE);
    }
}
