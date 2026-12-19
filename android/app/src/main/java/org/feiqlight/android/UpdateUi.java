package org.feiqlight.android;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
            automaticDialog = showNewVersionDialog(fresh);
        }));
    }

    private Dialog showNewVersionDialog(UpdateChecker fresh) {
        if (fresh.notes.isEmpty()) {
            return a.fileActionsUi.confirm("发现新版 " + fresh.version, "当前版本 " + BuildConfig.VERSION_NAME,
                    "打开下载页", () -> open(fresh));
        }
        LinearLayout panel = a.column();
        TextView summary = a.text("当前版本 " + BuildConfig.VERSION_NAME, 15,
                MainActivity.blendColor(a.INK, a.MUTED, .82f));
        summary.setPadding(a.dp(2), a.dp(2), a.dp(2), 0);
        panel.addView(summary);
        TextView[] notesView = new TextView[1];
        LinearLayout notesCard = createNotesCard(notesView);
        notesView[0].setText(fresh.notes);
        panel.addView(notesCard, a.settingsUi.settingSpacing(10, 0));
        LinearLayout actions = a.row();
        Button cancel = a.button("取消", false);
        GradientDrawable cancelBg = a.shape(a.PALE, MainActivity.CONTROL_RADIUS);
        cancelBg.setStroke(a.dp(1), a.LINE);
        cancel.setBackground(new RippleDrawable(ColorStateList.valueOf(a.accentSoftColor()), cancelBg, null));
        Button done = a.button("打开下载页", true);
        done.setTag("sheet-primary");
        LinearLayout.LayoutParams left = a.weight();
        left.rightMargin = a.dp(10);
        actions.addView(cancel, left);
        actions.addView(done, a.weight());
        panel.addView(actions, a.settingsUi.settingSpacing(14, 0));
        Dialog dialog = a.sheet("发现新版 " + fresh.version, panel, null, null);
        cancel.setOnClickListener(v -> dialog.dismiss());
        done.setOnClickListener(v -> {
            dialog.dismiss();
            open(fresh);
        });
        return dialog;
    }

    private LinearLayout createNotesCard(TextView[] bodyOut) {
        LinearLayout card = a.column();
        card.setTag("update-notes-card");
        card.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        card.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10));
        TextView heading = a.text("更新日志", 13, a.MUTED);
        heading.setTypeface(null, Typeface.BOLD);
        card.addView(heading);
        int maxHeight = a.dp(240);
        ScrollView scroll = new ScrollView(a) {
            @Override protected void onMeasure(int width, int height) {
                int cap = maxHeight;
                if (View.MeasureSpec.getMode(height) != View.MeasureSpec.UNSPECIFIED) {
                    cap = Math.min(cap, View.MeasureSpec.getSize(height));
                }
                super.onMeasure(width, View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST));
            }

            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                if (getParent() != null) {
                    int action = event.getActionMasked();
                    if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE)
                            && (canScrollVertically(1) || canScrollVertically(-1))) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                        getParent().requestDisallowInterceptTouchEvent(false);
                    }
                }
                return super.dispatchTouchEvent(event);
            }
        };
        a.themeScrollbar(scroll);
        TextView notesView = a.text("", 14, MainActivity.blendColor(a.INK, a.MUTED, .86f));
        notesView.setLineSpacing(a.dp(4), 1f);
        notesView.setTag("update-notes");
        scroll.addView(notesView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(-1, -2);
        scrollParams.topMargin = a.dp(6);
        card.addView(scroll, scrollParams);
        bodyOut[0] = notesView;
        return card;
    }

    void checkManually() {
        if (a.updateDialog != null && a.updateDialog.isShowing()) return;
        pause();
        LinearLayout content = a.column();
        TextView state = a.text("正在检查更新…", 15, a.INK);
        content.addView(state);
        TextView[] notesView = new TextView[1];
        LinearLayout notesCard = createNotesCard(notesView);
        notesCard.setVisibility(View.GONE);
        content.addView(notesCard, a.settingsUi.settingSpacing(10, 0));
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
                int compared = UpdateChecker.compare(result.version, BuildConfig.VERSION_NAME);
                if (compared > 0) {
                    state.setText("发现新版 " + result.version + "\n当前版本 " + BuildConfig.VERSION_NAME);
                    if (!result.notes.isEmpty()) {
                        notesView[0].setText(result.notes);
                        notesCard.setVisibility(View.VISIBLE);
                    }
                    download.setOnClickListener(v -> open(result));
                    download.setVisibility(View.VISIBLE);
                } else {
                    state.setText("当前已是最新版本 " + BuildConfig.VERSION_NAME);
                    if (compared == 0 && !result.notes.isEmpty()) {
                        notesView[0].setText(result.notes);
                        notesCard.setVisibility(View.VISIBLE);
                    }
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
