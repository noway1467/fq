package org.feiqlight.android;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import java.io.IOException;
import java.util.function.Consumer;

/** 后台剪贴板与截图同步共用一处权限和状态入口。 */
final class ClipboardSettingsUi {
    private final MainActivity a;

    ClipboardSettingsUi(MainActivity activity) { a = activity; }

    void confirmSync(Consumer<Boolean> confirmed) {
        LinearLayout box = a.column();
        box.addView(a.text("信任联系人并开启剪贴板同步", 15, a.INK), a.settingsUi.settingSpacing(0, 12));
        Switch screenshots = a.settingsUi.settingSwitch(
                "自动同步新增截图", a.service != null && a.service.screenshotSync.enabled());
        box.addView(screenshots, a.settingsUi.settingSpacing(0, 12));
        Button cancel = a.button("取消", false);
        Button accept = a.button("确认信任", true);
        accept.setTag("sheet-primary");
        box.addView(a.settingsUi.settingActions(cancel, accept));
        Dialog dialog = a.sheet("开启剪贴板同步", box, null, null);
        cancel.setOnClickListener(view -> dialog.dismiss());
        accept.setOnClickListener(view -> {
            boolean selected = screenshots.isChecked();
            dialog.dismiss();
            confirmed.accept(selected);
        });
    }

    void applyScreenshotChoice(boolean enabled) {
        if (a.service == null) return;
        if (enabled && ScreenshotSync.permissionState(a) != ScreenshotSync.Permission.FULL) {
            a.requestPermissions(ScreenshotSync.requestedPermissions(), ScreenshotSync.REQUEST);
            return;
        }
        if (a.service.screenshotSync.enabled() == enabled) return;
        try {
            a.service.screenshotSync.setEnabled(enabled);
        } catch (IOException failure) {
            a.error(failure.getMessage());
        }
    }

    void show() {
        if (a.service == null) {
            a.error("连接服务尚未就绪，请稍后重试");
            return;
        }
        ScreenshotSync screenshots = a.service.screenshotSync;
        ShizukuClipboard controller = a.service.shizukuClipboard;
        LinearLayout box = a.column();
        TextView latest = a.text(a.service.clipboardSync.status(), 13, a.MUTED);
        latest.setContentDescription("剪贴板最近同步状态");
        box.addView(latest, a.settingsUi.settingSpacing(0, 12));
        Switch capture = a.settingsUi.settingSwitch("自动同步新增截图", screenshots.enabled());
        box.addView(capture, a.settingsUi.settingSpacing(0, 8));
        box.addView(a.text("系统截屏未自动进入剪贴板时可开启；仅连接期间同步开启后 30 秒内的新截屏，锁屏暂停。",
                13, a.MUTED), a.settingsUi.settingSpacing(0, 8));
        TextView captureState = a.text(screenshots.status(), 14, a.INK);
        captureState.setContentDescription("截图同步状态");
        box.addView(captureState, a.settingsUi.settingSpacing(0, 8));
        Button photos = a.button("授予相册权限", false);
        photos.setContentDescription("授予相册权限");
        box.addView(photos, a.settingsUi.settingSpacing(0, 12));
        photos.setOnClickListener(view -> a.requestPermissions(
                ScreenshotSync.requestedPermissions(), ScreenshotSync.REQUEST));
        boolean[] restoringCapture = {false};
        capture.setOnCheckedChangeListener((view, value) -> {
            if (restoringCapture[0]) return;
            try {
                if (value && ScreenshotSync.permissionState(a) != ScreenshotSync.Permission.FULL) {
                    restoringCapture[0] = true;
                    capture.setChecked(false);
                    restoringCapture[0] = false;
                    a.requestPermissions(ScreenshotSync.requestedPermissions(), ScreenshotSync.REQUEST);
                } else {
                    screenshots.setEnabled(value);
                }
            } catch (IOException error) {
                restoringCapture[0] = true;
                capture.setChecked(screenshots.enabled());
                restoringCapture[0] = false;
                a.error(error.getMessage());
            }
            captureState.setText(screenshots.status());
        });
        Switch enabled = a.settingsUi.settingSwitch("使用 Shizuku 后台读取剪贴板", controller.enabled());
        box.addView(enabled, a.settingsUi.settingSpacing(0, 8));
        box.addView(
                a.text("授权后，在其他应用复制的文字和图片也会同步到已开启同步的联系人。图片须由来源应用提供可读取的剪贴板内容。仅连接期间读取，锁屏暂停；关闭或撤销授权立即停止。",
                        13, a.MUTED),
                a.settingsUi.settingSpacing(0, 12));
        TextView state = a.text(controller.status(), 14, a.INK);
        state.setContentDescription("Shizuku 剪贴板状态");
        box.addView(state, a.settingsUi.settingSpacing(0, 12));
        Button authorize = a.button("授权 / 重试", true);
        box.addView(authorize, a.settingsUi.settingSpacing(0, 8));
        Button open = a.button("打开 Shizuku", false);
        box.addView(open, a.settingsUi.settingSpacing(0, 8));
        Button help = a.button("安装与启动说明", false);
        box.addView(help, a.settingsUi.settingSpacing(0, 8));
        box.addView(a.text("需安装并启动 Shizuku 13+；部分系统重启后需要重新启动。", 12, a.MUTED));
        Dialog dialog = a.sheet("后台剪贴板", box, null, null);
        boolean[] restoring = {false};
        enabled.setOnCheckedChangeListener((view, value) -> {
            if (restoring[0]) return;
            try {
                controller.setEnabled(value);
            } catch (IOException failure) {
                restoring[0] = true;
                enabled.setChecked(controller.enabled());
                restoring[0] = false;
                a.error(failure.getMessage());
            }
            state.setText(controller.status());
        });
        authorize.setOnClickListener(view -> {
            try {
                if (!controller.enabled()) {
                    a.error("请先开启后台读取开关");
                    return;
                }
                controller.requestPermission();
            } catch (RuntimeException failure) {
                a.error(failure.getMessage());
            }
        });
        open.setOnClickListener(view -> {
            Intent intent = a.getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
            if (intent == null) {
                a.error("尚未安装 Shizuku，请查看安装与启动说明");
                return;
            }
            try {
                a.startActivity(intent);
            } catch (ActivityNotFoundException unavailable) {
                a.error("无法打开 Shizuku，请从桌面启动");
            }
        });
        help.setOnClickListener(view -> {
            try {
                a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/guide/setup/")));
            } catch (ActivityNotFoundException unavailable) {
                a.error("没有可用浏览器");
            }
        });
        Handler updates = new Handler(Looper.getMainLooper());
        Runnable refresh = new Runnable() {
            public void run() {
                if (!dialog.isShowing()) return;
                screenshots.stateChanged();
                captureState.setText(screenshots.status());
                latest.setText(a.service == null ? "连接服务未就绪" : a.service.clipboardSync.status());
                restoringCapture[0] = true;
                capture.setChecked(screenshots.enabled());
                restoringCapture[0] = false;
                photos.setVisibility(ScreenshotSync.permissionState(a) == ScreenshotSync.Permission.FULL
                        ? View.GONE : View.VISIBLE);
                state.setText(controller.status());
                authorize.setEnabled(controller.enabled() && controller.running());
                updates.postDelayed(this, 900);
            }
        };
        rikka.shizuku.Shizuku.OnRequestPermissionResultListener result = (request, grant) -> {
            if (request == ShizukuClipboard.REQUEST) state.setText(controller.status());
        };
        rikka.shizuku.Shizuku.addRequestPermissionResultListener(result);
        updates.post(refresh);
        dialog.setOnDismissListener(ignored -> {
            updates.removeCallbacks(refresh);
            rikka.shizuku.Shizuku.removeRequestPermissionResultListener(result);
        });
    }

    void permissionResult() {
        if (a.service == null) {
            a.error("连接服务未就绪，请重新开启截图同步");
            return;
        }
        ScreenshotSync.Permission permission = ScreenshotSync.permissionState(a);
        if (permission == ScreenshotSync.Permission.FULL) {
            try {
                a.service.screenshotSync.setEnabled(true);
            } catch (IOException failure) {
                a.error(failure.getMessage());
            }
        } else {
            a.service.screenshotSync.stateChanged();
            a.error(permission == ScreenshotSync.Permission.PARTIAL
                    ? "自动同步新截图需允许访问所有照片，仅部分照片授权无法监听新截屏"
                    : "自动同步新截图需要照片读取权限，请重新授权");
        }
    }
}
