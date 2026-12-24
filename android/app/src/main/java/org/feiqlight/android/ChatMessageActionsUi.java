package org.feiqlight.android;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;

/** 负责消息弹出菜单、多选、转发、删除/取消、回复栏、表情面板与消息发送。 */
final class ChatMessageActionsUi {
    private static final String[] EMOJI_GROUPS = {
        "😀 😃 😄 😁 😆 😅 😂 🤣 😊 😇 🙂 🙃 😉 😌 😍 🥰 😘 😋 😎 🤔 😭 😴 😡 🥺",
        "👍 👎 👏 🙌 🤝 🙏 👋 ✋ 👌 ✌️ 💪 👀 🧠 👩 👨 🧑 👧 👦 👶 👩‍💻 👨‍💻 👨‍👩‍👧‍👦 👍🏽 🫶",
        "❤️ 🧡 💛 💚 💙 💜 🖤 🤍 💕 💖 💗 💝 💔 💯 🔥 ✨ ⭐ 🌟 🎉 🎊 🎈 🎁 🎂 🥳",
        "🐶 🐱 🐭 🐹 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐸 🐷 🐵 🐔 🐧 🦄 🦋 🌸 🌹 🌻 🌈 ☀️ 🌙",
        "🍎 🍊 🍋 🍌 🍉 🍇 🍓 🍒 🥑 🍞 🥐 🍔 🍟 🍕 🍜 🍣 🍙 🍰 🍪 🍫 🍦 ☕ 🍵 🧋",
        "⚽ 🏀 🎾 🏆 🎮 🎯 🎵 🎧 🎤 🎸 🚀 ✈️ 🚗 🚲 🏠 🌍 💡 📚 ✏️ 📎 📁 ✅ ❌ 🇨🇳"
    };

    private static final long LOCATED_HOLD_MS = 1500L;
    private static final long LOCATED_FADE_MS = 500L;

    private final MainActivity a;
    private float locatedHighlightAlpha;
    private ValueAnimator locatedFadeAnimator;
    private final Runnable startLocatedFade = this::beginLocatedFade;
    private final Runnable finishLocatedFallback = () -> cancelLocatedHighlight(true);

    ChatMessageActionsUi(MainActivity activity) {
        this.a = activity;
    }

    void showEmoji() {
        if (a.editor == null) return;
        EditText input = a.editor;
        String peer = a.selected;
        int generation = a.editorGeneration;
        int start = Math.max(0, Math.min(input.getSelectionStart(), input.getSelectionEnd()));
        int end = Math.max(start, Math.max(input.getSelectionStart(), input.getSelectionEnd()));
        LinearLayout content = a.column();
        content.setContentDescription(I18n.t("表情网格"));
        List<Button> picks = new ArrayList<>();
        String[] categories = {"笑脸与心情", "手势与人物", "爱心与庆祝", "动物与自然", "食物与饮料", "活动与物品"};
        int cell = Math.max(
                a.dp(48),
                (int) Math.ceil(TypedValue.applyDimension(
                        TypedValue.COMPLEX_UNIT_SP, 24, a.getResources().getDisplayMetrics())) + a.dp(16));
        int columns = Math.max(1, Math.min(8, (a.getResources().getDisplayMetrics().widthPixels - a.dp(52)) / cell));
        for (int group = 0; group < EMOJI_GROUPS.length; group++) {
            TextView heading = a.text(I18n.t(categories[group]), 12, a.MUTED);
            heading.setPadding(a.dp(4), a.dp(group == 0 ? 0 : 12), 0, a.dp(8));
            content.addView(heading);
            GridLayout grid = new GridLayout(a);
            grid.setColumnCount(columns);
            content.addView(grid, new LinearLayout.LayoutParams(-1, -2));
            int index = 0;
            for (String emoji : EMOJI_GROUPS[group].split(" ")) {
                Button pick = a.button(emoji, false);
                pick.setTextSize(24);
                pick.setContentDescription(emoji);
                pick.setMinWidth(0);
                pick.setMinimumWidth(0);
                pick.setPadding(0, a.dp(4), 0, a.dp(4));
                pick.setBackground(new RippleDrawable(
                        ColorStateList.valueOf(a.accentSoftColor()),
                        null, a.shape(Color.WHITE, MainActivity.CONTROL_RADIUS)));
                // 系统大字号时按文字实际高度展开，保留最小触摸高度。
                pick.setMinHeight(a.dp(48));
                pick.setMinimumHeight(a.dp(48));
                GridLayout.LayoutParams p = new GridLayout.LayoutParams(
                        GridLayout.spec(index / columns), GridLayout.spec(index % columns, 1f));
                p.width = 0;
                p.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                grid.addView(pick, p);
                index++;
                picks.add(pick);
            }
        }
        Dialog dialog = a.sheet("表情", content, null, null);
        for (Button pick : picks) {
            pick.setOnClickListener(v -> {
                String emoji = pick.getText().toString();
                dialog.dismiss();
                if (a.editor != input || a.editorGeneration != generation || !a.selected.equals(peer)) return;
                if (MainActivity.insertEmoji(input, emoji, start, end)) input.requestFocus();
                else a.error("输入已满，未插入表情");
            });
        }
    }

    void forward(LanNode.Message message, LanNode.Peer source) {
        boolean shortText = message.files.isEmpty() && !MessageText.asFile(message.text);
        if (a.service == null || !a.service.online() && !(shortText && a.service.storage.autoRetry())) {
            a.error("请先连接局域网");
            return;
        }
        LinearLayout options = a.column();
        String hintText = message.files.isEmpty()
                ? I18n.t("转发文本 · 选择联系人后确认发送")
                : I18n.tf("转发 {0} 个附件及正文 · 选择联系人", message.files.size());
        TextView hint = a.text(hintText, 13, a.MUTED);
        hint.setPadding(a.dp(6), a.dp(4), a.dp(6), a.dp(14));
        options.addView(hint);
        LinearLayout contacts = a.column();
        ScrollView list = new ScrollView(a);
        list.addView(contacts);
        options.addView(list, new LinearLayout.LayoutParams(-1, a.dp(280)));
        final ChatStore.Conversation[] target = {null};
        final boolean[] submitted = {false};
        List<View> rows = new ArrayList<>();
        List<TextView> marks = new ArrayList<>();
        Button send = a.button(I18n.t("确认转发"), true);
        send.setEnabled(false);
        send.setAlpha(.45f);
        LinearLayout footer = a.row();
        footer.setGravity(Gravity.END);
        footer.setPadding(0, a.dp(16), 0, 0);
        footer.addView(send, new LinearLayout.LayoutParams(-2, -2));
        options.addView(footer);

        for (ChatStore.Conversation c : a.service.conversations()) {
            if (!c.peer.online && !(shortText && a.service.transfers.textOutbox.selectable(c.peer))) continue;
            LinearLayout item = a.conversationChoice(c, true);
            TextView mark = a.text("", 18, a.BLUE);
            mark.setGravity(Gravity.CENTER);
            item.addView(mark, new LinearLayout.LayoutParams(a.dp(28), a.dp(40)));
            marks.add(mark);
            item.setContentDescription(I18n.tf("转发给 {0}", c.displayName()));
            item.setFocusable(true);
            rows.add(item);
            contacts.addView(item, new LinearLayout.LayoutParams(-1, -2));
            item.setOnClickListener(v -> {
                if (submitted[0]) return;
                target[0] = c;
                for (int i = 0; i < rows.size(); i++) {
                    boolean chosen = rows.get(i) == v;
                    rows.get(i).setSelected(chosen);
                    rows.get(i).setBackground(
                            a.shape(chosen ? a.accentSoftColor() : a.SURFACE, MainActivity.CONTROL_RADIUS));
                    marks.get(i).setText(chosen ? "✓" : "");
                }
                send.setEnabled(true);
                send.setAlpha(1f);
            });
        }
        if (rows.isEmpty()) {
            contacts.addView(a.text(I18n.t("没有可转发的联系人，请检查连接或设备配对。"), 14, a.MUTED));
            list.getLayoutParams().height = a.dp(100);
        }
        Dialog chooser = a.sheet("转发到", options, null, null);
        send.setOnClickListener(v -> {
            if (submitted[0] || target[0] == null || a.service == null) return;
            ChatStore.Conversation chosen = target[0];
            int page = a.editorGeneration;
            submitted[0] = true;
            send.setEnabled(false);
            send.setText(I18n.t("正在转发…"));
            for (View item : rows) item.setEnabled(false);
            a.service.forward(source, message, chosen.peer, success -> {
                if (a.isDestroyed() || a.isFinishing()) return;
                submitted[0] = success;
                if (success) {
                    chooser.dismiss();
                    a.error("已提交转发");
                    if (page == a.editorGeneration && a.selected.equals(chosen.peer.id())) {
                        a.forceLatest = true;
                        a.changed();
                    }
                } else if (chooser.isShowing()) {
                    hint.setText(I18n.t("转发未完成，请检查附件或连接后重试。"));
                    send.setText(I18n.t("确认转发"));
                    send.setEnabled(true);
                    for (View item : rows) item.setEnabled(true);
                }
            });
        });
    }

    void showFullText(String value) {
        TextView content = a.text(MessageText.normalizeLineBreaks(value), a.messageSize(), a.INK);
        a.selectable(content);
        content.setPadding(a.dp(4), a.dp(10), a.dp(4), a.dp(12));
        a.sheet("消息全文（长按选择复制）", content, "关闭", Dialog::dismiss);
    }

    void messageActions(LanNode.Message message, LanNode.Peer source) {
        View anchor = a.messageViews.get(MainActivity.messageKey(message));
        showMessagePopup(message, source, anchor == null ? a.root : anchor, null, null, null);
    }

    void showMessagePopup(
            LanNode.Message message,
            LanNode.Peer source,
            View anchor,
            TextView text,
            Integer fileId,
            ActionMode mode) {
        a.closeMessagePopup();
        int generation = a.editorGeneration;
        List<MessageActionPopup.ActionItem> actions = new ArrayList<>();
        String body = MessageText.normalizeLineBreaks(message.text);
        actions.add(new MessageActionPopup.ActionItem("复制", !body.isEmpty() || !message.files.isEmpty(), false, () -> {
            CharSequence value = text == null ? null : text.getText();
            int start = text == null ? -1 : text.getSelectionStart();
            int end = text == null ? -1 : text.getSelectionEnd();
            String copied = value != null && start >= 0 && end >= 0 && start != end
                    ? value.subSequence(Math.min(start, end), Math.max(start, end)).toString()
                    : body;
            if (copied.isEmpty()) {
                copied = String.join("、", message.files.stream()
                        .filter(file -> fileId == null || file.id == fileId)
                        .map(file -> file.name)
                        .collect(Collectors.toList()));
            }
            a.fileActionsUi.copyText("消息", copied);
        }));
        actions.add(new MessageActionPopup.ActionItem("转发", source != null, false, () -> {
            if (source != null) forward(message, source);
        }));
        actions.add(new MessageActionPopup.ActionItem("引用", source != null && a.service != null, false, () -> {
            if (a.service == null || !a.selected.equals(source.id()) || generation != a.editorGeneration) return;
            a.service.setReply(source.id(), message);
            updateReplyBar();
            if (a.editor != null) a.editor.requestFocus();
        }));
        actions.add(new MessageActionPopup.ActionItem(
                fileId == null ? "删除消息" : "删除记录", source != null && a.service != null, true, () -> {
                    if (!a.selected.equals(source.id()) || generation != a.editorGeneration || a.service == null) {
                        return;
                    }
                    if (fileId == null) {
                        requestDeleteMessages(Collections.singletonList(message));
                    } else {
                        Protocol.Attachment file = message.files.stream()
                                .filter(item -> item.id == fileId).findFirst().orElseThrow();
                        ChatService current = a.service;
                        a.fileActionsUi.confirm(
                                "删除此附件记录？",
                                file.name + "\n" + I18n.t("将停止此附件尚未完成的传输并移除记录。同批其他附件、正文和本机文件保留。"),
                                "删除记录",
                                () -> {
                                    if (a.service == current
                                            && a.selected.equals(source.id())
                                            && generation == a.editorGeneration) {
                                        current.deleteAttachmentRecord(source, message, fileId);
                                    }
                                });
                    }
                }));
        boolean savedFiles = !message.outgoing && source != null && message.files.stream().anyMatch(
                file -> (fileId == null || file.id == fileId)
                        && a.chatFiles.get(
                                ChatService.fileKey(source.id(), message.number, file.id, false)) != null);
        if (savedFiles) {
            actions.add(new MessageActionPopup.ActionItem("删除文件", a.service != null, true, () -> {
                if (!a.selected.equals(source.id()) || generation != a.editorGeneration || a.service == null) {
                    return;
                }
                if (fileId == null) {
                    requestDeleteReceivedFiles(Collections.singletonList(message));
                } else {
                    Protocol.Attachment file = message.files.stream()
                            .filter(item -> item.id == fileId).findFirst().orElseThrow();
                    ChatService current = a.service;
                    a.fileActionsUi.confirm(
                            "删除这个文件？",
                            file.name + "\n" + I18n.t("将删除本机保存的文件，聊天记录与对方文件保留。此操作无法撤销。"),
                            "删除文件",
                            () -> {
                                if (a.service == current
                                        && a.selected.equals(source.id())
                                        && generation == a.editorGeneration) {
                                    current.deleteReceivedFile(source, message.number, file);
                                }
                            });
                }
            }));
        }
        actions.add(new MessageActionPopup.ActionItem("多选", source != null, false, () -> {
            if (a.selected.equals(source.id()) && generation == a.editorGeneration) {
                beginMessageSelection(message);
            }
        }));
        if (!message.outgoing && source != null && a.service != null && message.files.stream().anyMatch(file -> {
            if (fileId != null && file.id != fileId) return false;
            String key = ChatService.fileKey(source.id(), message.number, file.id, false);
            ChatService.FileProgress progress = a.cardUi.chatProgress(source.id(), message.number, file.id, false);
            String state = progress == null ? message.state : progress.state;
            return a.chatFiles.get(key) == null
                    && !Arrays.asList("已保存", "本机文件已删除", "已拒绝", "对方已取消发送", "已导入记录").contains(state);
        })) {
            actions.add(new MessageActionPopup.ActionItem(fileId == null ? "拒绝这批" : "拒绝此文件", true, true, () -> {
                if (a.service == null || !a.selected.equals(source.id()) || generation != a.editorGeneration) {
                    return;
                }
                if (fileId == null) {
                    a.requestRejectFiles(source, message.number);
                } else {
                    Protocol.Attachment target = message.files.stream()
                            .filter(file -> file.id == fileId).findFirst().orElseThrow();
                    a.requestRejectFile(source, message.number, target);
                }
            }));
        }
        boolean canCancel = message.outgoing && source != null && a.service != null
                && (fileId == null
                        ? TextOutbox.canStop(message) || a.service.canCancelOutgoing(source.id(), message.number)
                        : a.service.canCancelOutgoingFile(source.id(), message.number, fileId));
        if (canCancel) {
            actions.add(new MessageActionPopup.ActionItem("取消发送", true, true, () -> {
                if (!a.selected.equals(source.id()) || generation != a.editorGeneration) return;
                if (fileId == null) requestCancelOutgoing(message, source);
                else requestCancelOutgoingFile(source.id(), message, fileId, a::changed);
            }));
        }
        if (!MessageText.preview(body).equals(body)) {
            actions.add(new MessageActionPopup.ActionItem("全文", true, false, () -> showFullText(body)));
        }
        if (!message.files.isEmpty()) {
            actions.add(new MessageActionPopup.ActionItem("文件操作", source != null, false, () -> {
                if (source == null || !a.selected.equals(source.id()) || generation != a.editorGeneration) {
                    return;
                }
                Protocol.Attachment file = message.files.stream()
                        .filter(item -> fileId == null || item.id == fileId).findFirst().orElseThrow();
                Uri uri = a.chatFiles.get(
                        ChatService.fileKey(source.id(), message.number, file.id, message.outgoing));
                if (message.outgoing) a.fileActionsUi.sentFileActions(uri, file.name, message, source, file.id);
                else a.fileActionsUi.fileActions(source, message.number, file);
            }));
        }
        MessageActionPopup popup = new MessageActionPopup(a, actions);
        a.messageActionPopup = popup;
        a.messagePopupSelectionMode = mode;
        popup.setOnDismissListener(() -> {
            if (a.messageActionPopup == popup) {
                a.messageActionPopup = null;
                a.messagePopupSelectionMode = null;
                if (mode != null && a.selectionMode == mode) a.finishSelection();
            }
        });
        popup.showNear(anchor);
    }

    void beginMessageSelection(LanNode.Message message) {
        a.finishSelection();
        cancelLocatedHighlight(true);
        a.selectingMessages = true;
        a.messageMarks.clear();
        a.messageMarks.add(MainActivity.messageKey(message));
        updateMessageSelection();
    }

    void toggleMessage(LanNode.Message message) {
        String key = MainActivity.messageKey(message);
        if (!a.messageMarks.add(key)) a.messageMarks.remove(key);
        updateMessageSelection();
    }

    void endMessageSelection() {
        a.selectingMessages = false;
        a.messageMarks.clear();
        updateMessageSelection();
    }

    void highlightLocatedMessage(String key) {
        cancelLocatedHighlight(false);
        a.locatedMessage = key;
        locatedHighlightAlpha = 1f;
        updateMessageSelection();
        a.chatUpdates.postDelayed(startLocatedFade, LOCATED_HOLD_MS);
    }

    void cancelLocatedHighlight(boolean clearKey) {
        a.chatUpdates.removeCallbacks(startLocatedFade);
        a.chatUpdates.removeCallbacks(finishLocatedFallback);
        if (locatedFadeAnimator != null) {
            ValueAnimator running = locatedFadeAnimator;
            locatedFadeAnimator = null;
            running.cancel();
        }
        if (clearKey) {
            a.locatedMessage = null;
            locatedHighlightAlpha = 0f;
            updateMessageSelection();
        }
    }

    private void beginLocatedFade() {
        if (a.locatedMessage == null || a.selectingMessages || a.isDestroyed() || a.isFinishing()) {
            cancelLocatedHighlight(true);
            return;
        }
        if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) {
            a.chatUpdates.postDelayed(finishLocatedFallback, LOCATED_FADE_MS);
            return;
        }
        ValueAnimator fade = ValueAnimator.ofFloat(locatedHighlightAlpha, 0f);
        fade.setDuration(LOCATED_FADE_MS);
        fade.addUpdateListener(animation -> {
            locatedHighlightAlpha = (Float) animation.getAnimatedValue();
            applyLocatedRowHighlight();
        });
        fade.addListener(new AnimatorListenerAdapter() {
            private boolean canceled;

            @Override public void onAnimationCancel(Animator animation) {
                canceled = true;
            }

            @Override public void onAnimationEnd(Animator animation) {
                if (locatedFadeAnimator == animation) locatedFadeAnimator = null;
                if (!canceled) {
                    a.locatedMessage = null;
                    locatedHighlightAlpha = 0f;
                    updateMessageSelection();
                }
            }
        });
        locatedFadeAnimator = fade;
        fade.start();
    }

    private int rowHighlightColor(float factor) {
        int baseAlpha = a.isDarkTheme() ? 102 : 82;
        if (a.selectingMessages) baseAlpha = a.isDarkTheme() ? 60 : 42;
        int alpha = Math.max(0, Math.min(255, Math.round(baseAlpha * factor)));
        return Color.argb(alpha, Color.red(a.BLUE), Color.green(a.BLUE), Color.blue(a.BLUE));
    }

    private static final class RowHighlightDrawable extends ColorDrawable {
        private final Paint paint = new Paint();
        private int bleed;

        RowHighlightDrawable(int color, int bleed) {
            super(color);
            this.bleed = bleed;
        }

        void setBleed(int bleed) {
            this.bleed = bleed;
        }

        @Override public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            int color = getColor();
            if (bounds.isEmpty() || Color.alpha(color) == 0) return;
            paint.setColor(color);
            canvas.drawRect(bounds.left, bounds.top - bleed, bounds.right, bounds.bottom + bleed, paint);
        }
    }

    private void applyRowHighlight(View row, int color, int bleed) {
        if (row.getBackground() instanceof RowHighlightDrawable) {
            RowHighlightDrawable drawable = (RowHighlightDrawable) row.getBackground();
            drawable.setColor(color);
            drawable.setBleed(bleed);
            row.invalidate();
        } else {
            row.setBackground(new RowHighlightDrawable(color, bleed));
        }
        invalidateRowBleed(row);
    }

    private void clearRowHighlight(View row) {
        if (row.getBackground() != null) {
            row.setBackground(null);
            invalidateRowBleed(row);
        }
    }

    private void invalidateRowBleed(View row) {
        if (row.getParent() instanceof View) ((View) row.getParent()).invalidate();
    }

    private void applyLocatedRowHighlight() {
        if (a.selectingMessages || a.locatedMessage == null) return;
        ChatRow chatRow = a.chatRows.get(a.locatedMessage);
        if (chatRow == null || chatRow.row == null) return;
        if (locatedHighlightAlpha <= 0.005f) clearRowHighlight(chatRow.row);
        else applyRowHighlight(chatRow.row, rowHighlightColor(locatedHighlightAlpha), a.dp(2));
    }

    void updateMessageSelection() {
        if (a.messageSelectionBar != null) {
            a.messageSelectionBar.setVisibility(a.selectingMessages ? View.VISIBLE : View.GONE);
            a.messageSelectionCount.setText(I18n.tf("已选 {0} 条", a.messageMarks.size()));
            a.deleteSelectedMessages.setEnabled(!a.messageMarks.isEmpty());
            a.deleteSelectedFiles.setEnabled(a.messageRows.stream().anyMatch(
                    message -> a.messageMarks.contains(MainActivity.messageKey(message))
                            && !message.outgoing && !message.files.isEmpty()));
        }
        for (Map.Entry<String, View> entry : a.messageViews.entrySet()) {
            String key = entry.getKey();
            View bubble = entry.getValue();
            ChatRow chatRow = a.chatRows.get(key);
            View row = chatRow != null ? chatRow.row
                    : (bubble.getParent() instanceof View ? (View) bubble.getParent() : null);
            boolean marked = a.selectingMessages && a.messageMarks.contains(key);
            boolean located = !a.selectingMessages
                    && key.equals(a.locatedMessage)
                    && locatedHighlightAlpha > 0.005f;
            if (row != null) {
                if (marked) applyRowHighlight(row, rowHighlightColor(1f), a.dp(1));
                else if (located) applyRowHighlight(row, rowHighlightColor(locatedHighlightAlpha), a.dp(2));
                else clearRowHighlight(row);
            }
            bubble.setForeground(null);
            if (bubble.getBackground() instanceof BubbleDrawable) {
                ((BubbleDrawable) bubble.getBackground()).setBorder(marked ? a.dp(2) : 0, a.BLUE);
            }
        }
    }

    void requestCancelOutgoing(LanNode.Message message, LanNode.Peer target) {
        if (message == null || target == null || a.service == null) return;
        ChatService source = a.service;
        String peer = target.id();
        int generation = a.editorGeneration;
        String detail = message.files.isEmpty()
                ? "将停止继续发送这条尚未确认送达的消息。"
                : "将停止发送并撤销对方尚未接收的文件邀请；本机原文件会保留。";
        a.fileActionsUi.confirm("取消发送？", detail, "取消发送", () -> {
            if (a.service != source || !peer.equals(a.selected) || generation != a.editorGeneration) return;
            source.cancelOutgoing(peer, message, success -> {
                if (success
                        && !a.isDestroyed()
                        && !a.isFinishing()
                        && a.service == source
                        && peer.equals(a.selected)
                        && generation == a.editorGeneration) {
                    a.changed();
                }
            });
        });
    }

    void requestCancelOutgoingFile(
            String peer, LanNode.Message message, int fileId, Runnable refresh) {
        ChatService source = a.service;
        if (source == null) return;
        a.fileActionsUi.confirm("取消发送此文件？", "同批其他文件不受影响，本机原文件保留。", "取消此文件", () -> {
            if (a.service == source) {
                source.cancelOutgoingFile(peer, message, fileId, success -> {
                    if (success && a.service == source) refresh.run();
                });
            }
        });
    }

    void requestDeleteMessages(List<LanNode.Message> messages) {
        if (messages.isEmpty() || a.service == null) return;
        ChatService source = a.service;
        String peer = a.selected;
        int generation = a.editorGeneration;
        boolean undelivered = messages.stream()
                .anyMatch(message -> message.outgoing && source.hasUndeliveredOutgoing(peer, message));
        String body = undelivered
                ? "将停止发送尚未送达的消息并撤销对应文件邀请；只删除本机的消息记录，对方已收到的记录和本机附件文件会保留。"
                : "仅删除这台设备上的记录，对方记录和附件文件会保留。";
        String title = messages.size() == 1 ? I18n.t("删除这条消息？")
                : I18n.tf("删除选中的 {0} 条消息？", messages.size());
        a.fileActionsUi.confirm(title, body, "删除", () -> {
            if (a.service != source || !peer.equals(a.selected) || generation != a.editorGeneration) return;
            source.deleteMessages(peer, messages, success -> {
                if (success
                        && !a.isDestroyed()
                        && !a.isFinishing()
                        && a.service == source
                        && peer.equals(a.selected)
                        && generation == a.editorGeneration) {
                    endMessageSelection();
                    a.changed();
                }
            });
        });
    }

    void requestDeleteSelectedFiles() {
        List<LanNode.Message> selectedRows = new ArrayList<>();
        for (LanNode.Message message : a.messageRows) {
            if (a.messageMarks.contains(MainActivity.messageKey(message))) selectedRows.add(message);
        }
        requestDeleteReceivedFiles(selectedRows);
    }

    void requestDeleteReceivedFiles(List<LanNode.Message> selectedRows) {
        if (selectedRows.stream().noneMatch(message -> !message.outgoing && !message.files.isEmpty())) {
            a.error("所选消息没有接收附件，发送的原文件不能通过聊天删除");
            return;
        }
        if (a.service == null) {
            a.error("连接服务尚未就绪，请稍后重试");
            return;
        }
        ChatService source = a.service;
        String peer = a.selected;
        int generation = a.editorGeneration;
        a.fileActionsUi.confirm(
                "删除选中的本机文件？",
                "将删除所选消息中已保存的本机接收文件；聊天记录保留，正在接收或处理的文件及已删除文件自动跳过。此操作无法撤销。",
                "删除文件",
                () -> {
                    if (a.service != source || !peer.equals(a.selected) || generation != a.editorGeneration) {
                        return;
                    }
                    source.deleteReceivedFiles(peer, selectedRows, result -> {
                        if (a.isDestroyed()
                                || a.isFinishing()
                                || a.service != source
                                || !peer.equals(a.selected)
                                || generation != a.editorGeneration) {
                            return;
                        }
                        if (result.skippedBusy == 0) endMessageSelection();
                        a.changed();
                        if (result.deleted == 0 && result.skippedDeleted == 0 && result.skippedBusy == 0) {
                            a.error("所选消息没有已保存的本机文件（未接收附件请在传输任务中处理）");
                        } else {
                            a.error("已删除 " + result.deleted + " 个本机文件，" + result.skippedDeleted + " 个已删除跳过。"
                                    + (result.skippedBusy > 0 ? result.skippedBusy + " 个正在接收或处理的文件已跳过。" : "")
                                    + (result.unreceived > 0 ? "（另有 " + result.unreceived + " 个未接收附件未处理）" : ""));
                        }
                    });
                });
    }

    void send() {
        ChatStore.Conversation current = a.conversation(a.selected);
        if (a.sending) return;
        if (current == null) {
            a.error("会话尚未就绪，请稍后重试");
            return;
        }
        String value = MessageText.normalizeLineBreaks(a.editor.getText().toString());
        if (value.trim().isEmpty()) return;
        if (a.service == null || !a.service.online() &&
                (MessageText.asFile(value) || !a.service.transfers.textOutbox.selectable(current.peer))) {
            a.error("请先连接局域网");
            return;
        }
        a.sending = true;
        a.sendingPeer = a.selected;
        updateSendFeedback();
        String peer = a.selected;
        int page = a.editorGeneration;
        a.saveDraft();
        a.service.send(current.peer, value, success -> {
            if (a.isDestroyed() || a.isFinishing()) return;
            a.sending = false;
            a.sendingPeer = "";
            updateSendFeedback();
            if (success && a.selected.equals(peer) && page == a.editorGeneration) {
                a.forceLatest = true;
                a.changed();
            }
        });
    }

    void updateSendFeedback() {
        if (a.sendButton != null) {
            a.sendButton.setEnabled(!a.sending);
            a.sendButton.setAlpha(a.sending ? .5f : 1f);
            a.sendButton.setContentDescription(I18n.t(a.sending ? "正在发送，请勿重复点击" : "发送消息"));
        }
        if (a.sendStatus != null) {
            boolean pending = a.sending && a.selected.equals(a.sendingPeer);
            boolean longText = a.editor != null && MessageText.asFile(a.editor.getText().toString());
            a.sendStatus.setText(I18n.t(pending ? "正在发送…" : "长文本将作为 TXT 附件发送"));
            a.sendStatus.setVisibility(pending || longText ? View.VISIBLE : View.GONE);
        }
    }

    void updateReplyBar() {
        if (a.replyBar == null) return;
        LanNode.Message reply = a.service == null ? null : a.service.replyTarget(a.selected);
        a.replyBar.setVisibility(reply == null ? View.GONE : View.VISIBLE);
        if (reply != null) {
            ChatStore.Conversation contact = a.conversation(a.selected);
            String sender = reply.outgoing ? I18n.t("我") : contact == null ? I18n.t("对方") : contact.displayName();
            a.replyLabel.setText(sender + " · " + I18n.preview(ChatService.replySummary(reply)));
        }
    }
}
