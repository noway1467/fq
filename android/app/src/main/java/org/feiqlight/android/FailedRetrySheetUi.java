package org.feiqlight.android;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

/** 待重试失败项管理面板：展示当前筛选范围的具体失败文件名与原因，支持单条重试、移出重试列表与全部重试。 */
final class FailedRetrySheetUi {
    private static final int PAGE_SIZE = 50;
    private final MainActivity a;
    private final TransferTasksUi ui;
    private final LinearLayout container;
    private final TextView summaryView;
    private final TextView pageView;
    private final IconButton prevButton;
    private final IconButton nextButton;
    private final LinearLayout rows;
    private final TextView emptyView;
    private final List<TransferBatchActions.FailedEntry> entries = new ArrayList<>();
    private Dialog dialog;
    private int page;
    private boolean actionBusy;
    private boolean loading;
    private boolean reloadPending;
    private View retryAll;
    private boolean refreshScheduled;
    private final Runnable refresh = () -> {
        refreshScheduled = false;
        reload();
    };
    private ChatService.Observer observer;

    FailedRetrySheetUi(MainActivity activity, TransferTasksUi ui) {
        this.a = activity;
        this.ui = ui;
        this.container = a.column();

        LinearLayout header = a.row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        summaryView = a.text(I18n.t("正在读取传输记录…"), 13, a.MUTED);
        header.addView(summaryView, a.weight());
        prevButton = new IconButton(a, "previousPage", "上一页", a.BLUE);
        nextButton = new IconButton(a, "nextPage", "下一页", a.BLUE);
        pageView = a.text("", 12, a.MUTED);
        pageView.setPadding(a.dp(4), 0, a.dp(4), 0);
        prevButton.setOnClickListener(v -> {
            if (page > 0) {
                page--;
                render();
            }
        });
        nextButton.setOnClickListener(v -> {
            int totalPages = Math.max(1, (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE);
            if (page + 1 < totalPages) {
                page++;
                render();
            }
        });
        for (IconButton nav : new IconButton[]{prevButton, nextButton}) {
            nav.setVisibility(View.GONE);
            header.addView(nav, new LinearLayout.LayoutParams(a.dp(36), a.dp(36)));
        }
        pageView.setVisibility(View.GONE);
        header.addView(pageView, header.indexOfChild(nextButton), new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams headerParams = new LinearLayout.LayoutParams(-1, -2);
        headerParams.bottomMargin = a.dp(8);
        container.addView(header, headerParams);

        rows = a.column();
        container.addView(rows, new LinearLayout.LayoutParams(-1, -2));

        emptyView = a.text(I18n.t("当前没有待重试的失败项"), 14, a.MUTED);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(0, a.dp(24), 0, a.dp(24));
        emptyView.setVisibility(View.GONE);
        container.addView(emptyView, new LinearLayout.LayoutParams(-1, -2));

        TextView note = a.text(I18n.t("移出仅停止重试，保留原文件与记录"), 12, a.MUTED);
        note.setPadding(0, a.dp(8), 0, 0);
        container.addView(note, new LinearLayout.LayoutParams(-1, -2));
    }

    void show() {
        ChatService source = a.service;
        if (source == null || a.taskAdapter == null) return;
        dialog = a.sheet("待重试失败项", container, "全部重试", d -> {
            if (actionBusy || entries.isEmpty()) return;
            ui.batchActions.retryFailedCurrentScope();
            reload();
        });
        retryAll = dialog.getWindow().getDecorView().findViewWithTag("sheet-primary");
        retryAll.setEnabled(false);
        observer = new ChatService.Observer() {
            @Override public void changed() { reload(); }
            @Override public void transfersChanged() {
                if (refreshScheduled) return;
                refreshScheduled = true;
                source.main.postDelayed(refresh, 200);
            }
            @Override public void error(String text) { }
        };
        container.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { }
            @Override public void onViewDetachedFromWindow(View v) {
                source.main.removeCallbacks(refresh);
                source.remove(observer);
            }
        });
        source.observe(observer);
    }

    private void reload() {
        if (dialog == null || !dialog.isShowing() || a.isDestroyed()) return;
        if (a.service == null || a.taskAdapter == null || !a.taskAdapter.dialog.isShowing()) {
            dialog.dismiss();
            return;
        }
        if (loading) {
            reloadPending = true;
            return;
        }
        loading = true;
        ui.currentScopeTasks(scopeRows -> {
            loading = false;
            if (dialog == null || !dialog.isShowing() || a.isDestroyed()) return;
            List<TransferBatchActions.FailedEntry> next =
                    ui.batchActions.collectFailedEntries(scopeRows, System.currentTimeMillis());
            entries.clear();
            entries.addAll(next);
            int totalPages = Math.max(1, (entries.size() + PAGE_SIZE - 1) / PAGE_SIZE);
            if (page >= totalPages) page = totalPages - 1;
            render();
            if (reloadPending) {
                reloadPending = false;
                container.post(this::reload);
            }
        }, () -> {
            loading = false;
            reloadPending = false;
            if (dialog.isShowing()) dialog.dismiss();
        });
    }

    private void render() {
        int total = entries.size();
        int totalPages = Math.max(1, (total + PAGE_SIZE - 1) / PAGE_SIZE);
        summaryView.setVisibility(total == 0 ? View.GONE : View.VISIBLE);
        summaryView.setText(I18n.tf("当前筛选范围内共 {0} 项待重试", total));
        retryAll.setEnabled(total > 0 && !actionBusy);
        boolean paged = totalPages > 1;
        prevButton.setVisibility(paged ? View.VISIBLE : View.GONE);
        nextButton.setVisibility(paged ? View.VISIBLE : View.GONE);
        pageView.setVisibility(paged ? View.VISIBLE : View.GONE);
        if (paged) {
            prevButton.setEnabled(page > 0);
            nextButton.setEnabled(page + 1 < totalPages);
            prevButton.setColor(prevButton.isEnabled() ? a.BLUE : a.MUTED);
            nextButton.setColor(nextButton.isEnabled() ? a.BLUE : a.MUTED);
            pageView.setText((page + 1) + " / " + totalPages);
        }
        rows.removeAllViews();
        emptyView.setVisibility(total == 0 ? View.VISIBLE : View.GONE);
        rows.setVisibility(total == 0 ? View.GONE : View.VISIBLE);
        if (total == 0) return;
        int start = page * PAGE_SIZE;
        int end = Math.min(total, start + PAGE_SIZE);
        for (int i = start; i < end; i++) {
            rows.addView(buildCard(entries.get(i), i > start));
        }
    }

    private View buildCard(TransferBatchActions.FailedEntry entry, boolean topGap) {
        LinearLayout card = a.row();
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(a.dp(12), a.dp(10), a.dp(10), a.dp(10));
        GradientDrawable bg = a.shape(a.PALE, 12);
        bg.setStroke(a.dp(1), a.LINE);
        card.setBackground(bg);
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(-1, -2);
        if (topGap) cardParams.topMargin = a.dp(8);
        card.setLayoutParams(cardParams);

        FrameLayout badgeWrap = new FrameLayout(a);
        FileBadge badge = new FileBadge(a, entry.primaryFileName);
        int[] colors = FileBadge.kindColors(entry.primaryFileName, a.isDarkTheme());
        badge.bind(FileBadge.FILE, 0, colors[0], colors[1]);
        badgeWrap.addView(badge, new FrameLayout.LayoutParams(a.dp(38), a.dp(38), Gravity.CENTER));
        if (entry.fileCount > 1) {
            TextView pill = a.text("×" + entry.fileCount, 10, Color.WHITE);
            pill.setTypeface(null, Typeface.BOLD);
            pill.setPadding(a.dp(5), a.dp(1), a.dp(5), a.dp(1));
            pill.setBackground(a.shape(a.BLUE, 99));
            badgeWrap.addView(pill, new FrameLayout.LayoutParams(-2, -2, Gravity.END | Gravity.BOTTOM));
        }
        card.addView(badgeWrap, new LinearLayout.LayoutParams(a.dp(42), a.dp(42)));

        LinearLayout info = a.column();
        LinearLayout.LayoutParams infoParams = new LinearLayout.LayoutParams(0, -2, 1);
        infoParams.setMarginStart(a.dp(10));
        infoParams.setMarginEnd(a.dp(8));
        TextView title = a.text(entry.displayTitle, 14, a.INK);
        title.setTypeface(null, Typeface.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        info.addView(title, new LinearLayout.LayoutParams(-1, -2));

        TextView meta = a.text(entry.metaText, 12, a.MUTED);
        meta.setPadding(0, a.dp(3), 0, 0);
        info.addView(meta, new LinearLayout.LayoutParams(-1, -2));

        TextView reason = a.text(entry.failureReason, 12, ui.taskButtonInk(true));
        reason.setPadding(0, a.dp(3), 0, 0);
        info.addView(reason, new LinearLayout.LayoutParams(-1, -2));
        card.addView(info, infoParams);

        IconButton retryBtn = new IconButton(a, "refresh", I18n.tf("重试 {0}", entry.displayTitle), a.BLUE);
        retryBtn.setTag("retry:" + entry.id);
        retryBtn.setEnabled(!actionBusy);
        retryBtn.setOnClickListener(v -> {
            if (actionBusy) return;
            ui.batchActions.retryEntry(entry);
            reload();
        });
        card.addView(retryBtn, new LinearLayout.LayoutParams(a.dp(40), a.dp(40)));

        IconButton dismissBtn = new IconButton(a, "close", I18n.tf("移出 {0}", entry.displayTitle), a.MUTED);
        dismissBtn.setTag("dismiss:" + entry.id);
        dismissBtn.setEnabled(!actionBusy);
        dismissBtn.setOnClickListener(v -> {
            if (actionBusy) return;
            actionBusy = true;
            retryAll.setEnabled(false);
            retryBtn.setEnabled(false);
            dismissBtn.setEnabled(false);
            ui.batchActions.dismissEntry(entry, () -> {
                actionBusy = false;
                reload();
            });
        });
        LinearLayout.LayoutParams dismissParams = new LinearLayout.LayoutParams(a.dp(40), a.dp(40));
        dismissParams.setMarginStart(a.dp(4));
        card.addView(dismissBtn, dismissParams);
        return card;
    }
}
