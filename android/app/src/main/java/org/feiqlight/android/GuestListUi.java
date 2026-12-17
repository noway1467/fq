package org.feiqlight.android;

import android.app.Dialog;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class GuestListUi {
    private final MainActivity a;
    private final ChatService service;
    private final GuestSessions sessions;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinearLayout rows;
    private final List<GuestTransfer> displayed = new ArrayList<>();
    private final List<TextView> statuses = new ArrayList<>();
    private Dialog dialog;
    private String lastNotice;

    GuestListUi(MainActivity activity, ChatService source) {
        a = activity;
        service = source;
        sessions = source.guestHost.sessions;
        rows = a.column();
    }

    void show() {
        dialog = a.sheet("分享列表", rows, "新建分享", d -> {
            d.dismiss();
            if (service == a.service) a.guestSharingUi.showPanel(null);
        });
        Runnable tick = new Runnable() {
            @Override public void run() {
                if (!dialog.isShowing() || a.isDestroyed()) return;
                if (a.service != service || !service.online()) {
                    dialog.dismiss();
                    return;
                }
                refresh();
                handler.postDelayed(this, 1000);
            }
        };
        rows.addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(android.view.View view) { }
            @Override public void onViewDetachedFromWindow(android.view.View view) { handler.removeCallbacks(tick); }
        });
        tick.run();
    }

    private void refresh() {
        List<GuestTransfer> active = sessions.active();
        if (rows.getChildCount() == 0 || !active.equals(displayed)
                || !java.util.Objects.equals(sessions.notice, lastNotice)) {
            rows.removeAllViews();
            displayed.clear();
            statuses.clear();
            lastNotice = sessions.notice;
            if (lastNotice != null) {
                rows.addView(a.text(lastNotice, 13, a.MUTED));
                if (!sessions.isRestoring()) {
                    Button retry = action("重试恢复");
                    retry.setOnClickListener(v -> sessions.restore());
                    rows.addView(retry);
                }
            } else if (active.isEmpty()) {
                rows.addView(a.text("当前没有开放的分享", 14, a.MUTED));
            }
            for (GuestTransfer server : active) addRow(server);
        }
        for (int i = 0; i < displayed.size(); i++) {
            GuestTransfer server = displayed.get(i);
            String time = server.neverExpires ? "不过期" : GuestTransfer.formatRemaining(server.remainingMinutes());
            statuses.get(i).setText("开放中  ·  " + time + "  ·  端口 " + server.port());
        }
    }

    private Button action(String text) {
        Button button = a.button(text, false);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setTextSize(13);
        button.setPadding(a.dp(4), a.dp(6), a.dp(4), a.dp(6));
        return button;
    }

    private void addRow(GuestTransfer server) {
        LinearLayout card = a.column();
        card.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        card.setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(10));
        TextView title = a.text(server.title(), 15, a.INK);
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
            if (service == a.service && sessions.contains(server) && sessions.end(server)) refresh();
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
}
