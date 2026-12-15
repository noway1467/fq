package org.feiqlight.android;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.concurrent.CompletableFuture;

/** 仅前台窗口触发自动检查，后台连接服务和页面重建不弹更新提醒。 */
final class UpdateUi {
    static final String SETTING = "auto_check_updates";
    private final MainActivity a;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable delayed = this::automatic;
    private int epoch;
    private Dialog automaticDialog;
    private Runnable statusListener;
    UpdateChecks checks;

    UpdateUi(MainActivity activity) { a = activity; }

    String statusSummary() {
        return checks().statusSummary();
    }

    void observeStatus(Runnable listener) {
        statusListener = listener;
    }

    private void notifyStatusChanged() {
        if (statusListener != null) statusListener.run();
    }

    private UpdateChecks checks() {
        if (checks == null) checks = UpdateChecks.get(a);
        return checks;
    }

    void schedule() {
        pause();
        if (eligible()) ui.postDelayed(delayed, 5000);
    }

    void pause() {
        epoch++;
        ui.removeCallbacks(delayed);
    }

    void close() {
        pause();
        if (a.updateDialog != null) a.updateDialog.dismiss();
        if (automaticDialog != null) automaticDialog.dismiss();
    }

    private boolean eligible() {
        return a.resumed && !a.isDestroyed() && !a.isFinishing() && a.hasWindowFocus()
                && a.getSharedPreferences("settings", MainActivity.MODE_PRIVATE).getBoolean(SETTING, true);
    }

    private void automatic() {
        if (!eligible()) return;
        UpdateChecks source = checks();
        int started = epoch;
        int manual = source.manualRevision();
        CompletableFuture<UpdateChecker> result = source.due()
                ? source.check(false) : CompletableFuture.completedFuture(null);
        result.whenComplete((release, failure) -> ui.post(() -> {
            notifyStatusChanged();
            if (failure != null) {
                Log.i("FeiQ", "自动检查更新未完成", failure);
                return;
            }
            if (started != epoch || manual != source.manualRevision() || !eligible()) return;
            UpdateChecker fresh = source.unseen();
            if (fresh == null) return;
            source.notified(fresh);
            automaticDialog = a.fileActionsUi.confirm("发现新版 " + fresh.version, "当前版本 " + BuildConfig.VERSION_NAME,
                    "打开下载页", () -> open(fresh));
        }));
    }

    void checkManually() {
        if (a.updateDialog != null && a.updateDialog.isShowing()) return;
        pause();
        LinearLayout content = a.column();
        TextView state = a.text("正在检查更新…", 15, a.INK);
        content.addView(state);
        Button download = a.button("打开下载页", false);
        download.setVisibility(View.GONE);
        content.addView(download, a.settingsUi.settingSpacing(12, 0));
        Dialog dialog = a.sheet("检查更新", content, null, null);
        a.updateDialog = dialog;
        UpdateChecks source = checks();
        source.check(true).whenComplete((result, failure) -> ui.post(() -> {
            notifyStatusChanged();
            if (a.isDestroyed() || a.isFinishing() || !dialog.isShowing()) return;
            if (failure != null) {
                Log.i("FeiQ", "手动检查更新未完成", failure);
                state.setText(UpdateChecker.errorMessage(failure));
            } else {
                source.notified(result);
                if (UpdateChecker.compare(result.version, BuildConfig.VERSION_NAME) > 0) {
                    state.setText("发现新版 " + result.version + "\n当前版本 " + BuildConfig.VERSION_NAME);
                    download.setOnClickListener(v -> open(result));
                    download.setVisibility(View.VISIBLE);
                } else {
                    state.setText("当前已是最新版本 " + BuildConfig.VERSION_NAME);
                }
            }
        }));
    }

    private void open(UpdateChecker result) {
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(result.page)));
        } catch (ActivityNotFoundException unavailable) {
            a.error("系统没有可用的浏览器");
        }
    }
}
