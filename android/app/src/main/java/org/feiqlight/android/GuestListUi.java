package org.feiqlight.android;

import android.app.Dialog;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** 默认分享列表只展示开放中的分享；暂停与异常记录在独立「待恢复」视图管理。 */
final class GuestListUi {
    private final MainActivity a;
    private final ChatService service;
    private final GuestSessions sessions;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinearLayout container;
    private final TextView errorView;
    private final LinearLayout rows;
    private final List<GuestTransfer> displayed = new ArrayList<>();
    private final List<TextView> statuses = new ArrayList<>();
    private Dialog dialog;
    private TextView sheetTitle;
    private boolean showingSuspended;
    private String actionError;
    private String lastSignature;

    GuestListUi(MainActivity activity, ChatService source) {
        a = activity;
        service = source;
        sessions = source.guestHost.sessions;
        container = a.column();
        errorView = a.text("", 13, 0xffd24e54);
        errorView.setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(8));
        errorView.setBackground(a.shape(
                MainActivity.blendColor(0xffd24e54, a.SURFACE, a.isDarkTheme() ? .24f : .10f),
                MainActivity.CONTROL_RADIUS));
        LinearLayout.LayoutParams errParams = new LinearLayout.LayoutParams(-1, -2);
        errParams.bottomMargin = a.dp(10);
        errorView.setVisibility(View.GONE);
        container.addView(errorView, errParams);
        rows = a.column();
        container.addView(rows, new LinearLayout.LayoutParams(-1, -2));
    }

    void show() {
        open(false);
    }

    void showSuspended() {
        open(true);
    }

    private void open(boolean openSuspended) {
        showingSuspended = openSuspended;
        String initialTitle = openSuspended ? "待恢复分享" : "分享列表";
        dialog = a.sheet(initialTitle, container, "新建分享", d -> {
            d.dismiss();
            if (service == a.service) a.guestSharingUi.showPanel(null);
        });
        sheetTitle = findTitleView(dialog.getWindow().getDecorView(), I18n.t(initialTitle));
        Runnable tick = new Runnable() {
            @Override public void run() {
                if (!dialog.isShowing() || a.isDestroyed()) return;
                if (a.service != service || !service.online()) {
                    dialog.dismiss();
                    return;
                }
                refresh(false);
                handler.postDelayed(this, 1000);
            }
        };
        Runnable observed = () -> {
            if (!dialog.isShowing() || a.isDestroyed()) return;
            if (a.service != service || !service.online()) {
                dialog.dismiss();
                return;
            }
            refresh(true);
        };
        sessions.observe(observed);
        container.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) { }
            @Override public void onViewDetachedFromWindow(View view) {
                handler.removeCallbacks(tick);
                sessions.unobserve(observed);
            }
        });
        refresh(true);
        handler.postDelayed(tick, 1000);
    }

    private static TextView findTitleView(View root, String initialTitle) {
        if (root instanceof TextView && initialTitle.contentEquals(root.getContentDescription())) {
            return (TextView) root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = findTitleView(group.getChildAt(i), initialTitle);
                if (found != null) return found;
            }
        }
        return null;
    }

    private void updateTitle(int activeCount, int suspendedCount) {
        if (sheetTitle == null) return;
        String caption = showingSuspended
                ? (suspendedCount == 0 ? I18n.t("待恢复分享") : I18n.t("待恢复分享") + " · " + suspendedCount)
                : (activeCount == 0 ? I18n.t("分享列表") : I18n.t("分享列表") + " · " + activeCount);
        sheetTitle.setText(caption);
        sheetTitle.setContentDescription(caption);
    }

    private void showError(String message) {
        actionError = I18n.dynamic(message);
        errorView.setText(actionError);
        errorView.setVisibility(View.VISIBLE);
    }

    private void clearError() {
        actionError = null;
        errorView.setVisibility(View.GONE);
    }

    private void refresh(boolean force) {
        List<GuestTransfer> active = sessions.active();
        List<GuestSessions.SuspendedShare> pending = sessions.suspended();
        boolean restoring = sessions.isRestoring();
        updateTitle(active.size(), pending.size());
        if (actionError != null) {
            errorView.setText(actionError);
            errorView.setVisibility(View.VISIBLE);
        } else {
            errorView.setVisibility(View.GONE);
        }

        long now = System.currentTimeMillis();
        String signature = buildSignature(active, pending, restoring, now);
        if (force || rows.getChildCount() == 0 || !signature.equals(lastSignature)) {
            lastSignature = signature;
            rows.removeAllViews();
            displayed.clear();
            statuses.clear();
            if (showingSuspended) {
                renderSuspended(active, pending, restoring, now);
            } else {
                renderActive(active, pending, restoring);
            }
        }
        if (!showingSuspended) {
            for (int i = 0; i < displayed.size(); i++) {
                GuestTransfer server = displayed.get(i);
                String time = server.neverExpires ? I18n.t("不过期")
                        : I18n.dynamic(GuestTransfer.formatRemaining(server.remainingMinutes()));
                statuses.get(i).setText(I18n.t("开放中") + "  ·  " + time + "  ·  " + I18n.tf("端口 {0}", server.port()));
            }
        }
    }

    private String buildSignature(List<GuestTransfer> active, List<GuestSessions.SuspendedShare> pending,
                                  boolean restoring, long now) {
        StringBuilder sb = new StringBuilder();
        sb.append(showingSuspended ? "S|" : "A|").append(restoring).append('|');
        for (GuestTransfer server : active) {
            sb.append(System.identityHashCode(server)).append(',');
        }
        sb.append('|');
        for (GuestSessions.SuspendedShare item : pending) {
            sb.append(item.id).append(':').append(item.reason).append(':')
                    .append(item.canRetryAt(now)).append(':').append(sessions.isRetrying(item.id)).append(';');
        }
        return sb.toString();
    }

    static Button addPendingButton(MainActivity activity, LinearLayout parent) {
        Button button = activity.button(I18n.t("待恢复"), false);
        button.setTextSize(14);
        button.setTextColor(activity.BLUE);
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.bottomMargin = activity.dp(10);
        parent.addView(button, layout);
        return button;
    }

    static void updatePendingButton(Button button, int count, boolean restoring) {
        button.setVisibility(count > 0 || restoring ? View.VISIBLE : View.GONE);
        button.setText(count > 0 ? I18n.t("待恢复") + " · " + count : I18n.t("正在恢复分享…"));
    }

    private void renderActive(List<GuestTransfer> active, List<GuestSessions.SuspendedShare> pending,
                              boolean restoring) {
        if (!pending.isEmpty() || restoring) {
            Button openPending = addPendingButton(a, rows);
            updatePendingButton(openPending, pending.size(), restoring);
            openPending.setOnClickListener(v -> {
                clearError();
                showingSuspended = true;
                refresh(true);
            });
        }
        if (active.isEmpty()) {
            rows.addView(a.text(I18n.t("当前没有开放的分享"), 14, a.MUTED));
            return;
        }
        for (GuestTransfer server : active) addActiveRow(server);
    }

    private void renderSuspended(List<GuestTransfer> active, List<GuestSessions.SuspendedShare> pending,
                                 boolean restoring, long now) {
        LinearLayout top = a.row();
        top.setGravity(Gravity.CENTER_VERTICAL);
        Button back = action(active.isEmpty() ? I18n.t("返回列表") : I18n.t("开放中") + " · " + active.size());
        back.setPadding(a.dp(10), a.dp(6), a.dp(10), a.dp(6));
        back.setOnClickListener(v -> {
            clearError();
            showingSuspended = false;
            refresh(true);
        });
        top.addView(back, new LinearLayout.LayoutParams(-2, -2));

        boolean hasRetryable = false;
        for (GuestSessions.SuspendedShare item : pending) {
            if (item.canRetryAt(now)) {
                hasRetryable = true;
                break;
            }
        }
        if (hasRetryable) {
            Button retryAll = action(restoring ? "恢复中…" : "全部重试");
            retryAll.setTextColor(a.BLUE);
            retryAll.setEnabled(!restoring);
            retryAll.setPadding(a.dp(10), a.dp(6), a.dp(10), a.dp(6));
            retryAll.setOnClickListener(v -> retry(null));
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-2, -2);
            rp.leftMargin = a.dp(8);
            top.addView(retryAll, rp);
        }
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, -2);
        tp.bottomMargin = a.dp(10);
        rows.addView(top, tp);

        if (pending.isEmpty()) {
            rows.addView(a.text(I18n.t(restoring ? "正在检查待恢复分享…" : "当前没有待恢复的分享"), 14, a.MUTED));
            return;
        }
        for (GuestSessions.SuspendedShare item : pending) addSuspendedRow(item, now);
    }

    private void retry(String id) {
        if (service != a.service || !dialog.isShowing()) return;
        clearError();
        sessions.retry(id, confirmation -> {
            if (service != a.service || !dialog.isShowing() || !showingSuspended || a.isDestroyed()) return;
            if (confirmation.hasDifferentWifiOrigins()) {
                showError("无法确认这些分享来自同一 Wi-Fi，请逐条重试");
                return;
            }
            String detail = I18n.tf("系统无法识别原 Wi-Fi。请确认已连回创建分享时的网络。恢复后，持有原链接的人可再次访问这 {0} 条分享。",
                    confirmation.count());
            a.fileActionsUi.confirm("已连回原 Wi-Fi？", detail, "恢复分享", () -> {
                if (service != a.service || !dialog.isShowing() || a.isDestroyed()) return;
                if (!sessions.confirmWifi(confirmation)) showError("网络或分享状态已变化，请重新检查后重试");
            });
        });
        refresh(true);
    }

    private Button action(String text) {
        Button button = a.button(I18n.t(text), false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setTextSize(13);
        button.setPadding(a.dp(4), a.dp(6), a.dp(4), a.dp(6));
        return button;
    }

    private void addActiveRow(GuestTransfer server) {
        LinearLayout card = a.column();
        card.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        card.setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(10));
        TextView title = a.text(I18n.dynamic(server.title()), 15, a.INK);
        title.setTypeface(null, Typeface.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(title);
        TextView status = a.text("", 13, a.MUTED);
        status.setPadding(0, a.dp(4), 0, a.dp(10));
        card.addView(status);
        statuses.add(status);
        displayed.add(server);
        LinearLayout actions = a.row();
        Button copy = action("复制链接");
        copy.setTextColor(a.BLUE);
        copy.setOnClickListener(v -> {
            if (service != a.service || !sessions.contains(server)) return;
            try {
                List<String> addresses = server.loopback ? java.util.Collections.singletonList("127.0.0.1")
                        : service.localAddresses();
                if (addresses.isEmpty()) throw new IOException("等待局域网地址恢复");
                a.fileActionsUi.copyText("临时传输链接", server.url(addresses.get(0)));
            } catch (IOException error) { a.error(error.getMessage()); }
        });
        Button detail = action("查看详情");
        detail.setOnClickListener(v -> {
            if (a.service != service || !sessions.contains(server)) return;
            dialog.dismiss();
            a.guestSharingUi.showPanel(server);
        });
        Button end = action("结束分享");
        end.setTextColor(0xffd24e54);
        end.setOnClickListener(v -> {
            if (service != a.service || !sessions.contains(server)) return;
            if (sessions.end(server)) {
                clearError();
                refresh(true);
            } else {
                String message = sessions.lastError;
                showError(message == null || message.isEmpty() ? "分享未结束，请重试" : message);
            }
        });
        actions.addView(copy, a.weight());
        LinearLayout.LayoutParams middle = a.weight();
        middle.leftMargin = middle.rightMargin = a.dp(6);
        actions.addView(detail, middle);
        actions.addView(end, a.weight());
        card.addView(actions);
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.bottomMargin = a.dp(10);
        rows.addView(card, layout);
    }

    private void addSuspendedRow(GuestSessions.SuspendedShare item, long now) {
        boolean canRetry = item.canRetryAt(now);
        boolean busy = sessions.isRetrying(item.id);
        LinearLayout card = a.column();
        card.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        card.setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(10));
        TextView title = a.text(I18n.dynamic(item.displayName()), 15, a.INK);
        title.setTypeface(null, Typeface.BOLD);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(title);
        TextView reason = a.text(I18n.dynamic(item.reason), 13, 0xffd24e54);
        reason.setPadding(0, a.dp(4), 0, a.dp(10));
        reason.setMaxLines(3);
        reason.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(reason);

        LinearLayout actions = a.row();
        if (canRetry) {
            Button retry = action(busy ? "恢复中…" : "重试恢复");
            retry.setTextColor(a.BLUE);
            retry.setEnabled(!busy);
            retry.setOnClickListener(v -> retry(item.id));
            LinearLayout.LayoutParams left = a.weight();
            left.rightMargin = a.dp(8);
            actions.addView(retry, left);
        }
        Button remove = action(canRetry ? "结束分享" : "清理记录");
        remove.setTextColor(0xffd24e54);
        remove.setOnClickListener(v -> {
            if (service != a.service) return;
            try {
                sessions.endSuspended(item.id);
                clearError();
                refresh(true);
            } catch (IOException error) {
                showError(error.getMessage() == null || error.getMessage().isEmpty()
                        ? "记录未清理，请重试" : error.getMessage());
            }
        });
        actions.addView(remove, a.weight());
        card.addView(actions);
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.bottomMargin = a.dp(10);
        rows.addView(card, layout);
    }
}
