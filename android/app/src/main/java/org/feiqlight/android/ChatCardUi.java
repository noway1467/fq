package org.feiqlight.android;

import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.InsetDrawable;
import android.net.Uri;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.IncomingBatchState;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.TransferStage;

/** 负责聊天气泡内的文件卡片、媒体缩略图、状态徽章、多文件总进度、失败重试行与时间胶囊。 */
final class ChatCardUi {
    static final class ProgressBinding {
        final View view;
        final Runnable refresh;

        ProgressBinding(View view, Runnable refresh) {
            this.view = view;
            this.refresh = refresh;
        }
    }

    private final MainActivity a;

    ChatCardUi(MainActivity activity) {
        this.a = activity;
    }

    boolean isVisibleInChat(View target) {
        if (target == null || a.scroll == null || a.messages == null) return true;
        int viewport = a.scroll.getHeight();
        if (viewport <= 0 || target.getHeight() <= 0) return true;
        int top = 0;
        View current = target;
        while (current != null && current != a.messages) {
            top += current.getTop();
            if (!(current.getParent() instanceof View)) return false;
            current = (View) current.getParent();
        }
        if (current != a.messages) return false;
        int bottom = top + target.getHeight();
        int scrollY = a.scroll.getScrollY();
        return bottom >= scrollY && top <= scrollY + viewport;
    }

    ChatService.FileProgress chatProgress(LanNode.Message message, Protocol.Attachment file) {
        return chatProgress(a.selected, message.number, file.id, message.outgoing);
    }

    ChatService.FileProgress chatProgress(String peer, long packet, int id, boolean outgoing) {
        ChatService.FileProgress live = a.service == null ? null : a.service.progress(peer, packet, id, outgoing);
        ChatService.FileProgress snapshot = a.chatFileProgress.get(ChatService.fileKey(peer, packet, id, outgoing));
        return IncomingOfferCompletion.displayProgress(outgoing, snapshot, live);
    }

    boolean chatSaved(LanNode.Message message, Protocol.Attachment file) {
        String key = ChatService.fileKey(a.selected, message.number, file.id, message.outgoing);
        ChatService.FileProgress progress = a.service == null ? null
                : a.service.progress(a.selected, message.number, file.id, message.outgoing);
        // 后台快照之后的新保存/删除结果优先，旧进度不能覆盖重新检查的文件存在性。
        if (progress != null
                && progress != a.chatFileProgress.get(key)
                && ChatService.wasStored(progress.state)) {
            return !progress.state.equals("本机文件已删除");
        }
        return a.chatFiles.get(key) != null;
    }

    CardState cardState(
            LanNode.Message message, Protocol.Attachment file, ChatStore.Conversation conversation) {
        CardState card = new CardState();
        ChatService.FileProgress progress = chatProgress(message, file);
        int fileIndex = message.files.indexOf(file);
        boolean outgoingUnavailable = message.outgoing
                && fileIndex < message.localPaths.size()
                && a.chatFiles.get(ChatService.fileKey(a.selected, message.number, file.id, true)) == null;
        boolean saved = !message.outgoing && conversation != null && chatSaved(message, file);
        int percent = progress != null ? progress.percent : saved ? 100 : 0;
        String state = progress != null ? progress.state
                : message.outgoing
                        ? (a.service.offering(a.selected, message.number, file.id)
                                ? "等待对方接收" : "历史邀请 · 无活动传输")
                        : saved ? "已保存" : "待接收 · 点击接收";
        if (!message.outgoing && (progress == null || !MainActivity.taskActive(progress.state))) {
            if (saved) {
                state = "已保存";
                percent = 100;
            } else if (a.unavailableChatFiles.contains(
                    ChatService.fileKey(a.selected, message.number, file.id, false))) {
                state = ReceivedStorage.UNAVAILABLE;
                percent = 100;
            } else if (ChatService.wasStored(message.state)
                    || progress != null && ChatService.wasStored(progress.state)) {
                state = "本机文件已删除";
                percent = 0;
            }
        }
        if (outgoingUnavailable
                && !MainActivity.taskEnded(state)
                && !state.equals("已发送（非保存确认）")
                && !state.contains("已撤销")
                && !(progress != null
                        && (TransferStage.movingBytes(state) || TransferStage.finishing(state)))) {
            state = "文件已删除或不可用";
        }
        if (MainActivity.taskComplete(state)) percent = 100;
        card.percent = percent;
        card.active = progress != null && MainActivity.taskActive(state);
        card.receivable = !message.outgoing
                && !saved
                && !card.active
                && (state.startsWith("待接收")
                        || state.contains("重试")
                        || state.contains("续传")
                        || state.contains("点击接收"));
        card.ended = !card.active && !card.receivable && (message.outgoing ? outgoingUnavailable : !saved);
        String prefix = TransferStage.showsPercent(state, percent) ? percent + "% · " : "";
        boolean moving = TransferStage.movingBytes(state);
        if (progress != null) state = progress.displayStage(state);
        String displayState = I18n.dynamic(state);
        card.label = progress != null && progress.bytesPerSecond > 0 && moving
                ? prefix + MainActivity.size((long) progress.bytesPerSecond) + "/s · " + displayState
                : prefix + displayState + " · " + MainActivity.size(file.size);
        return card;
    }

    private TextView fileTitle(String name, int size, int color) {
        TextView title = a.text(name, size, color);
        // 先关闭单行模式的横向滚动，再限制行数，短文件名按实际高度显示。
        title.setSingleLine(false);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        return title;
    }

    MediaPreview.Thumbnail addMediaPreview(
            LinearLayout bubble,
            LanNode.Message m,
            Protocol.Attachment f,
            ChatStore.Conversation conversation,
            Uri uri,
            String fileKey,
            boolean solo,
            boolean groupFirst,
            int maxWidth,
            int mediaInset,
            int tail,
            int gap,
            float density,
            Runnable actions,
            Runnable longActions) {
        int[] original = a.chatMedia.get(fileKey);
        if (original == null) original = new int[]{1600, 900};
        int width = Math.min(a.dp(solo ? 280 : 260), maxWidth - (solo ? mediaInset * 2 + tail : a.dp(35)));
        int[] box = mediaBox(
                original[0], original[1], width, a.dp(solo ? 320 : 240),
                a.dp(solo ? 148 : 120), a.dp(solo ? 100 : 76), density);
        int badgeBand = 0;
        if (solo) {
            TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
            paint.setTextSize(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, 11, a.getResources().getDisplayMetrics()));
            badgeBand = a.dp(10) + paint.getFontMetricsInt(null);
            box[1] = Math.max(box[1], 2 * badgeBand + a.dp(48));
        }
        float round = a.dp(solo ? 12 : 10);
        float sharp = a.dp(4);
        float[] corners = {round, round, round, round};
        if (solo) {
            corners = m.outgoing
                    ? new float[]{round, groupFirst ? round : sharp, sharp, round}
                    : new float[]{groupFirst ? round : sharp, round, round, sharp};
        }
        int back = m.outgoing ? a.outgoingColor() : a.SURFACE;
        MediaPreview.Thumbnail frame = a.media.chatThumbnail(
                uri, f.name,
                new MediaPreview.Look(
                        box[0], box[1], corners,
                        MainActivity.blendColor(a.INK, back, a.isDarkTheme() ? .14f : .07f),
                        a.MUTED, a.isDarkTheme() ? 0x24ffffff : 0x14000000),
                () -> a.openFile(uri, f.name, false), longActions);
        if (solo) frame.reserveBadges(badgeBand);
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(box[0], box[1]);
        layout.topMargin = gap;
        bubble.addView(frame, layout);
        if (!solo) {
            a.fileProgressViews.add(addMediaStatus(frame, m, f, conversation));
            TextView caption = fileTitle(f.name, 12, m.outgoing ? a.outgoingMeta() : a.MUTED);
            caption.setMinHeight(a.dp(26));
            caption.setGravity(Gravity.CENTER_VERTICAL);
            caption.setContentDescription(f.name + "，" + I18n.t("文件操作"));
            bubble.addView(caption, new LinearLayout.LayoutParams(box[0], -2));
            caption.setOnClickListener(v -> actions.run());
            caption.setOnLongClickListener(v -> {
                longActions.run();
                return true;
            });
        }
        return frame;
    }

    void addFileCard(
            LinearLayout bubble,
            LanNode.Message message,
            Protocol.Attachment file,
            ChatStore.Conversation conversation,
            Uri uri,
            int width,
            int gap,
            Runnable tap,
            Runnable actions) {
        String peer = a.selected;
        ChatService source = a.service;
        LinearLayout card = a.row();
        card.setMinimumHeight(a.dp(52));
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(width, -2);
        layout.topMargin = gap;
        bubble.addView(card, layout);
        FileBadge badge = new FileBadge(a, file.name);
        int[] initialColors = FileBadge.kindColors(file.name, a.isDarkTheme());
        badge.bind(FileBadge.FILE, 0, initialColors[0], initialColors[1]);
        card.addView(badge, new LinearLayout.LayoutParams(a.dp(44), a.dp(44)));
        LinearLayout words = a.column();
        LinearLayout.LayoutParams textLayout = a.weight();
        textLayout.leftMargin = a.dp(10);
        card.addView(words, textLayout);
        TextView name = fileTitle(file.name, 15, a.INK);
        name.setTypeface(null, Typeface.BOLD);
        words.addView(name);
        TextView label = a.text("", 12, message.outgoing ? a.outgoingMeta() : a.MUTED);
        // 停流时会追加等待提示，窄屏下仍要显示末尾的文件大小。
        label.setPadding(0, a.dp(3), 0, 0);
        words.addView(label);
        card.setContentDescription(file.name + "，"
                + I18n.t(message.outgoing && uri == null ? "文件已删除或不可用"
                        : uri != null ? "文件操作" : "接收文件"));
        card.setOnClickListener(v -> tap.run());
        card.setOnLongClickListener(v -> {
            actions.run();
            return true;
        });
        // 取消接收只放在叉号和状态文字上，点击文件名仍打开操作面板，避免误触清除断点。
        View.OnClickListener control = v -> {
            if (a.service != source || source == null || !a.selected.equals(peer)) return;
            if (badge.mode() != FileBadge.RECEIVING) {
                card.performClick();
                return;
            }
            // 排队时还没有下载任务，点击前复核当前进度，避免把已结束的接收重新排队。
            ChatService.FileProgress p = chatProgress(message, file);
            if (p != null && MainActivity.taskActive(p.state)) {
                source.cancelFile(peer, message.number, file.id);
            }
        };
        badge.setOnClickListener(control);
        label.setOnClickListener(control);
        badge.setOnLongClickListener(v -> card.performLongClick());
        label.setOnLongClickListener(v -> card.performLongClick());
        String[] lastSignature = {null};
        Runnable update = () -> {
            if (a.service != source || source == null || !a.selected.equals(peer)) return;
            CardState state = cardState(message, file, conversation);
            int[] colors = state.ended
                    ? new int[]{a.PALE, a.MUTED}
                    : FileBadge.kindColors(file.name, a.isDarkTheme());
            int icon = state.active
                    ? (message.outgoing ? FileBadge.SENDING : FileBadge.RECEIVING)
                    : state.receivable ? FileBadge.DOWNLOAD : FileBadge.FILE;
            String signature = icon + "|" + state.percent + "|" + colors[0] + "|" + colors[1] + "|" + state.label;
            if (signature.equals(lastSignature[0])) return;
            lastSignature[0] = signature;
            a.progressCardUpdates++;
            badge.bind(icon, state.percent, colors[0], colors[1]);
            if (!state.label.contentEquals(label.getText())) {
                label.setText(state.label);
                badge.setContentDescription(file.name + "，" + state.label);
            }
        };
        a.fileProgressViews.add(new ProgressBinding(card, update));
        update.run();
    }

    void addMultiFileTotal(
            LinearLayout bubble,
            LanNode.Message m,
            ChatStore.Conversation conversation,
            int maxWidth,
            String cardPeer) {
        TextView total = a.text("", 12, a.MUTED);
        total.setMaxWidth(maxWidth - a.dp(35));
        bubble.addView(total);
        ChatService sourceService = a.service;
        ChatStore.Conversation sourceConversation = conversation;
        Runnable update = () -> {
            if (a.service != sourceService || !cardPeer.equals(a.selected)) return;
            double bytes = 0;
            double done = 0;
            int received = 0, kept = 0, refused = 0, canceled = 0, unavailable = 0, changed = 0;
            for (Protocol.Attachment file : m.files) {
                ChatService.FileProgress p = chatProgress(m, file);
                String state = p == null ? m.state : p.state;
                boolean complete = "对方已校验保存".equals(state);
                int percent = p == null ? 0 : p.percent;
                if (!m.outgoing && sourceConversation != null) {
                    boolean saved = chatSaved(m, file);
                    boolean offline = a.unavailableChatFiles.contains(ChatService.fileKey(cardPeer, m.number, file.id, false));
                    complete = saved || offline || ChatService.wasStored(state);
                    if (saved) kept++;
                    else if (offline) unavailable++;
                }
                if (complete) received++;
                else if (IncomingBatchState.REFUSED.equals(state) || "对方已拒绝".equals(state)) refused++;
                else if (IncomingBatchState.CANCELED.equals(state) || "已取消发送".equals(state)) canceled++;
                else if ("原附件已改变".equals(state)) changed++;
                double weight = Math.max(1, file.size);
                bytes += weight;
                done += weight * (complete ? 100 : percent) / 100.0;
            }
            String label = I18n.tf(m.outgoing ? "对方已保存 {0} / {1}" : "已接收 {0} / {1}", received, m.files.size());
            if (received + refused + canceled + changed < m.files.size())
                label = I18n.tf("总进度 {0}%", (int) (done * 100 / bytes)) + " · " + label;
            if (unavailable > 0) label += " · " + I18n.tf("暂不可用 {0}", unavailable);
            else if (!m.outgoing && kept < received) label += " · " + I18n.tf("本机保留 {0}", kept);
            if (refused > 0) label += " · " + I18n.tf("拒绝 {0}", refused);
            if (canceled > 0) label += " · " + I18n.tf("取消 {0}", canceled);
            if (changed > 0) label += " · " + I18n.tf("原附件已改变 {0}", changed);
            if (!label.contentEquals(total.getText())) {
                total.setText(label);
                a.progressCardUpdates++;
            }
        };
        a.fileProgressViews.add(new ProgressBinding(total, update));
        update.run();
    }

    void addRetryRow(LinearLayout bubble, LanNode.Message m, ChatStore.Conversation conversation) {
        String status = I18n.t(LanNode.Message.STOPPED_TEXT.equals(m.state) ? "已停止自动发送" : "发送未确认");
        TextView retry = a.text(status + " · " + I18n.t("点击重试"), 13, a.BLUE);
        retry.setPadding(0, a.dp(8), 0, a.dp(8));
        bubble.addView(retry);
        retry.setOnClickListener(v -> {
            if (conversation == null || a.service == null) return;
            final LanNode.Peer retryPeer = conversation.peer;
            final int retryGeneration = a.editorGeneration;
            a.fileActionsUi.confirm(
                    "重新发送",
                    "将更新原消息，不新增气泡；对方旧版客户端可能无法长期去重。",
                    "重新发送",
                    () -> {
                        if (a.service == null
                                || retryGeneration != a.editorGeneration
                                || !a.selected.equals(retryPeer.id())) {
                            return;
                        }
                        retry.setEnabled(false);
                        a.service.retryMessage(retryPeer, m, success -> {
                            if (a.isDestroyed()) return;
                            retry.setEnabled(!success);
                            if (success
                                    && retryGeneration == a.editorGeneration
                                    && a.selected.equals(retryPeer.id())) {
                                a.forceLatest = true;
                                a.changed();
                            }
                        });
                    });
        });
    }

    TextView addTimestampRow(
            LinearLayout bubble, LanNode.Message m, boolean solo, FrameLayout soloFrame, int maxWidth, ChatRow row) {
        // 时间行保留整行点击高度并延伸到气泡底边，文字在行内垂直居中，气泡底部不再空出一截。
        TextView stamp = a.text("", 10, solo ? Color.WHITE : m.outgoing ? a.outgoingMeta() : a.MUTED);
        String timeText = m.time > 0
                ? new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(m.time))
                : "";
        stamp.setText(LanNode.Message.WAITING_TEXT.equals(m.state)
                ? (timeText.isEmpty() ? I18n.t(m.state) : timeText + " · " + I18n.t(m.state))
                : a.messageMeta(timeText, m, true, solo));
        stamp.append(stamp.length() == 0 ? "···" : "  ···");
        if (m.outgoing && !m.files.isEmpty() && "已送达".equals(m.state)) {
            String peer = a.selected;
            ChatService source = a.service;
            ProgressBinding binding = new ProgressBinding(stamp, () -> {
                if (a.service != source || !peer.equals(a.selected)) return;
                CharSequence meta = a.messageMeta(timeText, m, true, solo);
                String display = meta.length() == 0 ? "···" : meta + "  ···";
                if (!display.contentEquals(stamp.getText())) stamp.setText(display);
            });
            row.progress.add(binding);
            a.fileProgressViews.add(binding);
        }
        stamp.setMaxWidth(maxWidth - a.dp(35));
        if (soloFrame != null) {
            int near = a.dp(6);
            int reach = a.dp(10);
            stamp.setSingleLine();
            stamp.setEllipsize(TextUtils.TruncateAt.START);
            stamp.setGravity(Gravity.CENTER);
            stamp.setBackground(new InsetDrawable(a.shape(0x73000000, 10), reach, reach, near, near));
            stamp.setPadding(reach + a.dp(7), reach + a.dp(2), near + a.dp(7), near + a.dp(2));
            int frameWidth = soloFrame.getLayoutParams().width;
            stamp.setMaxWidth(MediaPreview.video(m.files.get(0).name) ? frameWidth * 3 / 5 : frameWidth);
            soloFrame.addView(stamp, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END));
        } else {
            stamp.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            bubble.addView(stamp, new LinearLayout.LayoutParams(-1, -2));
        }
        return stamp;
    }

    ProgressBinding addMediaStatus(
            MediaPreview.Thumbnail frame,
            LanNode.Message message,
            Protocol.Attachment file,
            ChatStore.Conversation conversation) {
        String peer = a.selected;
        ChatService source = a.service;
        TextView label = a.text("", 11, Color.WHITE);
        label.setSingleLine();
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setMaxWidth(frame.getLayoutParams().width - a.dp(12));
        label.setPadding(a.dp(7), a.dp(2), a.dp(7), a.dp(2));
        label.setBackground(a.shape(0x73000000, 10));
        FrameLayout.LayoutParams layout = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        layout.leftMargin = a.dp(6);
        layout.topMargin = a.dp(6);
        frame.addView(label, layout);
        String[] lastSignature = {null};
        Runnable update = () -> {
            if (a.service != source || source == null || !a.selected.equals(peer)) return;
            CardState state = cardState(message, file, conversation);
            int shownPercent = state.active ? state.percent : -1;
            String signature = shownPercent + "|" + state.label;
            if (signature.equals(lastSignature[0])) return;
            lastSignature[0] = signature;
            a.progressCardUpdates++;
            if (!state.label.contentEquals(label.getText())) {
                label.setText(state.label);
                label.setContentDescription(file.name + "，" + state.label);
            }
            frame.setProgress(shownPercent);
        };
        update.run();
        return new ProgressBinding(frame, update);
    }

    static int[] mediaBox(
            int width, int height, int maxWidth, int maxHeight, int minWidth, int minHeight,
            float density) {
        // 普通照片保留比例；极长、极宽和小图才限制最小边，用居中裁切填满圆角框。
        float scale = Math.min(density, Math.min((float) maxWidth / width, (float) maxHeight / height));
        return new int[]{
            Math.max(Math.min(minWidth, maxWidth), Math.round(width * scale)),
            Math.max(Math.min(minHeight, maxHeight), Math.round(height * scale))
        };
    }
}
