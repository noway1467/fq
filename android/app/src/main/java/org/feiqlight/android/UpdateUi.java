package org.feiqlight.android;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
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

    Dialog showNewVersionDialog(UpdateChecker fresh) {
        if (fresh.notes.isEmpty()) {
            return a.fileActionsUi.confirm(I18n.tf("发现新版 {0}", fresh.version),
                    I18n.tf("当前版本 {0}", BuildConfig.VERSION_NAME),
                    "打开下载页", () -> open(fresh));
        }
        LinearLayout panel = a.column();
        TextView summary = a.text(I18n.tf("当前版本 {0}", BuildConfig.VERSION_NAME), 14, a.MUTED);
        summary.setPadding(a.dp(2), 0, a.dp(2), 0);
        panel.addView(summary);
        LinearLayout[] notesList = new LinearLayout[1];
        LinearLayout notesCard = createNotesCard(notesList);
        populateNotes(notesList[0], fresh.notes);
        panel.addView(notesCard, a.settingsUi.settingSpacing(12, 0));
        Button cancel = a.button(I18n.t("取消"), false);
        Button done = a.button(I18n.t("打开下载页"), true);
        done.setTag("sheet-primary");
        panel.addView(a.settingsUi.settingActions(cancel, done), a.settingsUi.settingSpacing(16, 0));
        Dialog dialog = a.sheet(I18n.tf("发现新版 {0}", fresh.version), panel, null, null);
        cancel.setOnClickListener(v -> dialog.dismiss());
        done.setOnClickListener(v -> {
            dialog.dismiss();
            open(fresh);
        });
        return dialog;
    }

    private LinearLayout createNotesCard(LinearLayout[] listOut) {
        LinearLayout card = a.column();
        card.setTag("update-notes-card");
        GradientDrawable cardBg = a.shape(a.PALE, 14);
        cardBg.setStroke(a.dp(1), a.LINE);
        card.setBackground(cardBg);
        card.setPadding(a.dp(14), a.dp(12), a.dp(10), a.dp(12));
        TextView heading = a.text(I18n.t("更新日志"), 12, a.MUTED);
        heading.setTypeface(null, Typeface.BOLD);
        card.addView(heading);
        int maxHeight = a.dp(360);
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
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setScrollbarFadingEnabled(true);
        a.themeScrollbar(scroll);
        LinearLayout list = a.column();
        list.setTag("update-notes");
        list.setPadding(0, a.dp(2), a.dp(8), a.dp(2));
        scroll.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(-1, -2);
        scrollParams.topMargin = a.dp(8);
        card.addView(scroll, scrollParams);
        listOut[0] = list;
        return card;
    }

    private void populateNotes(LinearLayout list, String notes) {
        list.removeAllViews();
        list.setContentDescription(notes);
        String[] lines = notes.split("\n");
        java.util.List<String> nonEmpty = new java.util.ArrayList<>(lines.length);
        for (String line : lines) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) nonEmpty.add(trimmed);
        }
        int bodyColor = MainActivity.blendColor(a.INK, a.MUTED, .82f);
        int dotColor = MainActivity.blendColor(a.BLUE, a.INK, .86f);
        for (int i = 0; i < nonEmpty.size(); i++) {
            String line = nonEmpty.get(i);
            View itemView;
            if (line.startsWith("• ")) {
                String content = line.substring(2).trim();
                int colon = findTitleSeparator(content);
                LinearLayout row = new LinearLayout(a);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.TOP);
                View dot = new View(a);
                dot.setBackground(a.shape(dotColor, 99));
                LinearLayout.LayoutParams dotParams = new LinearLayout.LayoutParams(a.dp(6), a.dp(6));
                dotParams.topMargin = a.dp(7);
                dotParams.rightMargin = a.dp(10);
                row.addView(dot, dotParams);
                LinearLayout textColumn = a.column();
                if (colon > 0) {
                    TextView itemTitle = a.text(content.substring(0, colon).trim(), 14, a.INK);
                    itemTitle.setTypeface(null, Typeface.BOLD);
                    textColumn.addView(itemTitle);
                    String detail = content.substring(colon + 1).trim();
                    if (!detail.isEmpty()) {
                        TextView itemBody = a.text(detail, 13.5f, bodyColor);
                        itemBody.setLineSpacing(a.dp(4), 1f);
                        textColumn.addView(itemBody, a.settingsUi.settingSpacing(3, 0));
                    }
                } else {
                    TextView itemBody = a.text(content, 14, bodyColor);
                    itemBody.setLineSpacing(a.dp(4), 1f);
                    textColumn.addView(itemBody);
                }
                row.addView(textColumn, a.weight());
                itemView = row;
            } else {
                boolean headingStyle = line.length() <= 24;
                TextView paragraph = a.text(line, 14, headingStyle ? a.INK : bodyColor);
                if (headingStyle) paragraph.setTypeface(null, Typeface.BOLD);
                else paragraph.setLineSpacing(a.dp(4), 1f);
                itemView = paragraph;
            }
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            if (i + 1 < nonEmpty.size()) params.bottomMargin = a.dp(11);
            list.addView(itemView, params);
        }
    }

    private static int findTitleSeparator(String text) {
        int limit = Math.min(text.length() - 1, 28);
        for (int index = 1; index < limit; index++) {
            char ch = text.charAt(index);
            if (ch == '：') return index;
            if (ch == ':' && index + 1 < text.length() && text.charAt(index + 1) == ' ') return index;
        }
        return -1;
    }

    void checkManually() {
        if (a.updateDialog != null && a.updateDialog.isShowing()) return;
        pause();
        LinearLayout content = a.column();
        TextView state = a.text(I18n.t("正在检查更新…"), 15, a.INK);
        content.addView(state);
        TextView subtitle = a.text("", 13.5f, a.MUTED);
        subtitle.setVisibility(View.GONE);
        content.addView(subtitle, a.settingsUi.settingSpacing(4, 0));
        LinearLayout[] notesList = new LinearLayout[1];
        LinearLayout notesCard = createNotesCard(notesList);
        notesCard.setVisibility(View.GONE);
        content.addView(notesCard, a.settingsUi.settingSpacing(12, 0));
        Button download = a.button(I18n.t("打开下载页"), true);
        download.setTag("sheet-primary");
        download.setVisibility(View.GONE);
        content.addView(download, a.settingsUi.settingSpacing(16, 0));
        Dialog dialog = a.sheet("检查更新", content, null, null);
        a.updateDialog = dialog;
        UpdateChecks source = checks();
        source.check(true).whenComplete((result, failure) -> ui.post(() -> {
            notifyStatusChanged();
            if (a.isDestroyed() || a.isFinishing() || !dialog.isShowing()) return;
            if (failure != null) {
                Log.i("FeiQ", "手动检查更新未完成", failure);
                state.setText(I18n.dynamic(UpdateChecker.errorMessage(failure)));
            } else {
                source.notified(result);
                int compared = UpdateChecker.compare(result.version, BuildConfig.VERSION_NAME);
                if (compared > 0) {
                    state.setText(I18n.tf("发现新版 {0}", result.version));
                    state.setTypeface(null, Typeface.BOLD);
                    subtitle.setText(I18n.tf("当前版本 {0}", BuildConfig.VERSION_NAME));
                    subtitle.setVisibility(View.VISIBLE);
                    if (!result.notes.isEmpty()) {
                        populateNotes(notesList[0], result.notes);
                        notesCard.setVisibility(View.VISIBLE);
                    }
                    download.setOnClickListener(v -> open(result));
                    download.setVisibility(View.VISIBLE);
                } else {
                    state.setText(I18n.tf("当前已是最新版本 {0}", BuildConfig.VERSION_NAME));
                    if (compared == 0 && !result.notes.isEmpty()) {
                        populateNotes(notesList[0], result.notes);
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
