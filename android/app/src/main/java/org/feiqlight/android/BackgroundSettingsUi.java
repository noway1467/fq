package org.feiqlight.android;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import java.io.IOException;

final class BackgroundSettingsUi {
    private final MainActivity activity;
    private Dialog dialog;
    private boolean awaitingAssist;

    BackgroundSettingsUi(MainActivity activity) { this.activity = activity; }

    void handleIntent(Intent intent) {
        if (intent == null || !(BackgroundRuntime.PAGE.equals(intent.getAction())
                || "android.service.quicksettings.action.QS_TILE_PREFERENCES".equals(intent.getAction()))) return;
        intent.setAction(null);
        show();
    }

    void show() {
        if (dialog != null && dialog.isShowing()) return;
        BackgroundRuntime runtime = BackgroundRuntime.get(activity);
        LinearLayout box = activity.column();
        TextView status = activity.text(runtime.status(), 15, activity.INK);
        status.setContentDescription("后台连接状态");
        box.addView(status, activity.settingsUi.settingSpacing(0, 12));
        Switch enabled = activity.settingsUi.settingSwitch("后台常驻", runtime.enabled());
        box.addView(enabled, activity.settingsUi.settingSpacing(0, 12));
        Button assist = activity.button(assistAction(), false);
        box.addView(assist, activity.settingsUi.settingSpacing(0, 8));
        assist.setOnClickListener(view -> {
            if (runtime.canRecoverAssist()) {
                try { runtime.setEnabled(true); }
                catch (IOException failure) { activity.error(failure.getMessage()); }
                return;
            }
            awaitingAssist = true;
            openAssist();
        });
        Button retry = activity.button("重试连接", false);
        box.addView(retry, activity.settingsUi.settingSpacing(0, 8));
        retry.setOnClickListener(view -> {
            try {
                runtime.setEnabled(true);
            } catch (IOException failure) {
                activity.error(failure.getMessage());
            }
        });
        Button clipboard = activity.button("后台剪贴板与截图", false);
        box.addView(clipboard, activity.settingsUi.settingSpacing(0, 8));
        clipboard.setOnClickListener(view -> activity.clipboardSettingsUi.show());
        TextView clipboardStatus = activity.text(runtime.clipboardStatus(), 13, activity.MUTED);
        box.addView(clipboardStatus, activity.settingsUi.settingSpacing(0, 12));
        Button power = activity.button("电池与后台权限", false);
        box.addView(power, activity.settingsUi.settingSpacing(0, 12));
        power.setOnClickListener(view -> activity.startActivity(new Intent(
                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)));
        dialog = activity.sheet("后台常驻", box, null, null);
        boolean[] restoring = {false};
        Switch hide = activity.settingsUi.settingSwitch("常驻时隐藏任务卡片", runtime.hideRecents());
        box.addView(hide, activity.settingsUi.settingSpacing(0, 8));
        box.addView(activity.text("隐藏后可从通知或桌面返回。已授权 Shizuku 时，常驻期间自动恢复后台辅助。",
                12, activity.MUTED), activity.settingsUi.settingSpacing(0, 12));
        hide.setOnCheckedChangeListener((button, checked) -> {
            if (restoring[0]) return;
            try { runtime.setHideRecents(checked); }
            catch (IOException failure) { activity.error(failure.getMessage()); }
            restoring[0] = true;
            hide.setChecked(runtime.hideRecents());
            restoring[0] = false;
        });
        enabled.setOnCheckedChangeListener((button, checked) -> {
            if (restoring[0]) return;
            try {
                if (checked && !runtime.bound() && !runtime.canRecoverAssist()) {
                    awaitingAssist = true;
                    openAssist();
                } else {
                    awaitingAssist = false;
                    runtime.setEnabled(checked);
                }
            } catch (IOException failure) {
                activity.error(failure.getMessage());
            }
            restoring[0] = true;
            enabled.setChecked(runtime.enabled());
            restoring[0] = false;
            status.setText(runtime.status());
        });
        Handler updates = new Handler(Looper.getMainLooper());
        Runnable refresh = new Runnable() {
            @Override public void run() {
                if (dialog == null || !dialog.isShowing()) return;
                if (awaitingAssist && runtime.bound() && activity.resumed) {
                    awaitingAssist = false;
                    try {
                        runtime.setEnabled(true);
                    } catch (IOException failure) {
                        activity.error(failure.getMessage());
                    }
                }
                status.setText(runtime.status());
                assist.setText(assistAction());
                assist.setVisibility(runtime.bound() ? android.view.View.GONE : android.view.View.VISIBLE);
                retry.setVisibility(runtime.canRetry() ? android.view.View.VISIBLE : android.view.View.GONE);
                clipboardStatus.setText(runtime.clipboardStatus());
                restoring[0] = true;
                enabled.setChecked(runtime.enabled());
                hide.setChecked(runtime.hideRecents());
                restoring[0] = false;
                updates.postDelayed(this, 1000);
            }
        };
        updates.post(refresh);
        dialog.setOnDismissListener(ignored -> {
            awaitingAssist = false;
            updates.removeCallbacks(refresh);
            dialog = null;
        });
    }

    private String assistAction() {
        BackgroundRuntime runtime = BackgroundRuntime.get(activity);
        if (runtime.canRecoverAssist()) return "恢复后台辅助";
        AccessibilityManager manager = activity.getSystemService(AccessibilityManager.class);
        ComponentName component = new ComponentName(activity, BackgroundAssistService.class);
        if (manager != null) {
            for (AccessibilityServiceInfo service : manager.getEnabledAccessibilityServiceList(
                    AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
                if (component.equals(ComponentName.unflattenFromString(service.getId()))) {
                    return "重开后台辅助";
                }
            }
        }
        return "开启后台辅助";
    }

    private void openAssist() {
        Intent intent = new Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS");
        intent.putExtra("android.intent.extra.COMPONENT_NAME",
                new ComponentName(activity, BackgroundAssistService.class));
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            // 部分厂商的详情页只允许系统应用打开，普通应用须退回公开列表。
            activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        }
    }

}
