package org.feiqlight.android;

import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;

/** 辅助绑定范围内的不可交互窗口；失败只有限重试，不改变系统权限。 */
final class BackgroundKeepAliveOverlay {
    private final BackgroundAssistService service;
    private final Handler main = new Handler(Looper.getMainLooper());
    private View view;
    private int attempts;
    private int generation;
    private boolean retryPending;
    private String status = "后台辅助已连接";

    BackgroundKeepAliveOverlay(BackgroundAssistService service) { this.service = service; }
    boolean active() { return view != null && view.isAttachedToWindow(); }
    String status() { return status; }

    void update() {
        BackgroundRuntime runtime = BackgroundRuntime.get(service);
        if (!runtime.allowed()) {
            close();
            return;
        }
        if (view != null || retryPending || attempts >= 3) return;
        attach(generation);
    }

    private void attach(int version) {
        BackgroundRuntime runtime = BackgroundRuntime.get(service);
        if (version != generation || !runtime.allowed() || !service.connected()
                || view != null || attempts >= 3) return;
        retryPending = false;
        attempts++;
        View candidate = new View(service);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(1, 1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;
        params.alpha = 0;
        params.setTitle("飞Q后台辅助");
        try {
            service.getSystemService(WindowManager.class).addView(candidate, params);
            view = candidate;
            status = "后台辅助已连接";
        } catch (WindowManager.BadTokenException unavailable) {
            status = attempts < 3 ? "正在连接后台辅助" : "后台辅助窗口未就绪，请重开辅助";
            if (attempts < 3) {
                retryPending = true;
                main.postDelayed(() -> attach(version), attempts * 500L);
            }
        } catch (RuntimeException failure) {
            attempts = 3;
            status = "后台辅助窗口不可用，请重开辅助";
            android.util.Log.w("FeiQ", "后台辅助窗口挂接失败", failure);
        }
        runtime.changed();
    }

    void close() {
        generation++;
        main.removeCallbacksAndMessages(null);
        View previous = view;
        view = null;
        attempts = 0;
        retryPending = false;
        if (previous != null) {
            try {
                service.getSystemService(WindowManager.class).removeViewImmediate(previous);
            } catch (IllegalArgumentException detached) {
                // 系统撤销无障碍时窗口可能已先移除。
            }
        }
    }
}
