package org.feiqlight.android;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.feiqlight.android.SendPreparationQueue.Preparation;
import org.feiqlight.android.SendPreparationQueue.Phase;

/** 操作跟随本次排队实例，重发沿用磁盘 ID 时不能复用上次的回调。 */
final class SendPreparationCardsUi extends LinearLayout {
    private final MainActivity a;
    private final Preparation item;
    private final ChatService source;
    private final int generation, revision, width, first;
    private final Phase phase;
    private final boolean draft, partial;
    private final TextView status;
    private final LinearLayout previews;
    private int slots;
    Dialog menu;

    static void append(MainActivity a, List<Preparation> preparing, List<View> children,
            int maxWidth, float density, int budget) {
        Set<String> keys = new HashSet<>();
        for (Preparation item : preparing) {
            keys.add(item.id);
            SendPreparationCardsUi row = (SendPreparationCardsUi) a.preparationRows.get(item.id);
            int width = Math.min(maxWidth, a.dp(290));
            if (row == null || row.item != item || !row.current() || row.width != width) {
                row = new SendPreparationCardsUi(a, item, width, density, budget);
                a.preparationRows.put(item.id, row);
            } else if (row.slots != SendPreparationPreview.slots(item, budget)) {
                // 媒体额度只更新预览区，菜单与确认操作仍属于原卡片。
                row.bindPreviews(budget);
            }
            budget = Math.max(0, budget - row.slots);
            row.status.setText(item.state);
            children.add(row);
        }
        a.preparationRows.keySet().retainAll(keys);
    }

    private SendPreparationCardsUi(MainActivity a, Preparation item, int width, float density, int budget) {
        super(a);
        this.a = a;
        this.item = item;
        this.width = width;
        generation = a.editorGeneration;
        revision = item.previewRevision;
        first = item.submitted;
        source = a.service;
        phase = item.phase;
        draft = phase == Phase.DRAFT;
        partial = item.awaitingContinue;
        setGravity(Gravity.END | Gravity.BOTTOM);
        setPadding(a.dp(4), 0, a.dp(4), 0);
        setTag("preparation:" + item.id);
        LayoutParams spacing = new LayoutParams(-1, -2);
        spacing.bottomMargin = a.dp(10);
        setLayoutParams(spacing);
        LinearLayout card = a.column();
        card.setPadding(a.dp(8), a.dp(6), a.dp(15), a.dp(4));
        card.setBackground(new BubbleDrawable(a.outgoingColor(), a.bubbleShadow(), density, true, true, true));
        addView(card, new LayoutParams(width, -2));
        if (item.reply != null) {
            TextView quote = a.text("引用 · " + ChatService.replySummary(item.reply), 12, a.outgoingMeta());
            quote.setSingleLine();
            quote.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(quote);
        }
        previews = a.column();
        card.addView(previews);
        bindPreviews(budget);
        LinearLayout footer = a.row();
        footer.setGravity(Gravity.CENTER_VERTICAL);
        status = a.text(item.state, 12, a.outgoingMeta());
        status.setTag("preparation-status");
        status.setPadding(a.dp(4), 0, 0, 0);
        status.setMaxLines(3);
        status.setEllipsize(TextUtils.TruncateAt.END);
        footer.addView(status, a.weight());
        card.addView(footer, new LayoutParams(-1, -2));
        if (draft || partial) {
            FrameLayout warning = new FrameLayout(a);
            TextView sign = a.text("!", 15, Color.WHITE);
            sign.setTypeface(Typeface.DEFAULT_BOLD);
            sign.setGravity(Gravity.CENTER);
            sign.setIncludeFontPadding(false);
            sign.setBackground(a.shape(0xffef4558, 99));
            warning.addView(sign, new FrameLayout.LayoutParams(a.dp(21), a.dp(21), Gravity.CENTER));
            warning.setTag("preparation-warning");
            warning.setContentDescription(draft ? "未发送，打开草稿操作" : "部分已发送，查看剩余操作");
            warning.setFocusable(true);
            warning.setOnClickListener(v -> actions());
            footer.addView(warning, new LayoutParams(a.dp(44), a.dp(36)));
        } else {
            IconButton cancel = new IconButton(a, "close", "取消发送", a.outgoingMeta());
            cancel.setTag("preparation-cancel");
            cancel.setOnClickListener(v -> {
                if (current()) source.cancelPreparation(item.id);
            });
            footer.addView(cancel, new LayoutParams(a.dp(44), a.dp(36)));
        }
        LayoutParams portrait = new LayoutParams(a.dp(48), a.dp(48));
        portrait.leftMargin = a.dp(6);
        addView(a.messageListUi.buildPortrait(true, null, item.peer, generation), portrait);
    }

    private boolean current() {
        return a.service == source && a.editorGeneration == generation && a.selected.equals(item.peer)
                && a.preparationRows.get(item.id) == this
                && item.phase == phase && partial == item.awaitingContinue && first == item.submitted
                && revision == item.previewRevision
                && !item.canceled && source.preparations.preparing.contains(item);
    }

    private void bindPreviews(int budget) {
        previews.removeAllViews();
        slots = SendPreparationPreview.bind(a, item, previews, width - a.dp(23), budget, this::actions, this::current);
    }

    private void actions() {
        if (!current() || menu != null && menu.isShowing()) return;
        String scope = item.tree == null ? (item.uris.size() - first) + " 个文件" : "文件夹";
        LinearLayout options = a.column();
        ChatStore.Conversation contact = a.conversation(item.peer);
        String name = contact == null ? item.target.name : contact.displayName();
        menu = a.sheet(name + " · " + scope, options, null, null);
        options.addView(a.text(item.state, 14, a.MUTED));
        if (draft || partial) {
            a.fileActionsUi.fileAction(options, menu, draft ? "重新发送" : "继续剩余", () -> {
                if (!current()) return;
                if (draft) source.preparations.retry(item);
                else source.preparations.continueRemaining(item);
            });
            options.getChildAt(options.getChildCount() - 1).setTag("preparation-resume");
        }
        String action = draft ? "删除草稿" : partial ? "取消剩余" : "取消发送";
        a.fileActionsUi.fileAction(options, menu, action, () -> {
            if (!current()) return;
            String detail = draft ? scope : name + " · " + scope
                    + (partial ? "\n已提交的邀请和原文件保留。" : "\n原文件保留。");
            menu = a.fileActionsUi.confirm(action + "？", detail, action, () -> {
                if (current()) source.cancelPreparation(item.id);
            });
        });
        options.getChildAt(options.getChildCount() - 1).setTag("preparation-delete");
        a.fileActionsUi.fileAction(options, menu, "取消", () -> {});
    }

    @Override protected void onDetachedFromWindow() {
        // 列表重排会同步移除再插入同一行；下一轮只关闭真正离页或已失效的操作。
        if (menu != null && menu.isShowing()) {
            source.main.post(() -> {
                if (!isAttachedToWindow() || !current()) menu.dismiss();
            });
        }
        super.onDetachedFromWindow();
    }
}
