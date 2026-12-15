package org.feiqlight.android;

import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;

/** 负责聊天页消息列表渲染、气泡构建、文件/媒体卡片、进度刷新与历史定位滚动。 */
final class ChatMessageListUi {
    private final MainActivity a;
    private final Set<Long> displayedIncoming = new HashSet<>();
    private long latestDisplayedTime = Long.MIN_VALUE;
    private int unseenIncoming;

    ChatMessageListUi(MainActivity activity) {
        this.a = activity;
    }

    void resetScrollTracking(boolean preserveState) {
        displayedIncoming.clear();
        latestDisplayedTime = Long.MIN_VALUE;
        if (!preserveState) unseenIncoming = 0;
    }

    void renderChatPage(ChatService.ChatPage page) {
        a.chatFiles.clear();
        a.chatFiles.putAll(page.files);
        a.unavailableChatFiles.clear();
        a.unavailableChatFiles.addAll(page.unavailable);
        a.chatMedia.clear();
        a.chatMedia.putAll(page.media);
        a.chatFileProgress.clear();
        a.chatFileProgress.putAll(page.progress);
        renderMessages(page.rows);
    }

    void renderMessages(List<LanNode.Message> rows) {
        boolean sent = rows.stream()
                .anyMatch(message -> message.outgoing && !a.displayedOutgoing.contains(message.number));
        if (!a.historySignature.isEmpty()
                && !sent
                && !a.forceLatest
                && a.pendingMessageLocation == null
                && a.scroll instanceof ChatScroll
                && ((ChatScroll) a.scroll).moving()) {
            a.deferredChatRows = rows;
            return;
        }
        a.deferredChatRows = null;
        a.messageRows = new ArrayList<>(rows);
        Set<String> availableKeys = new HashSet<>();
        for (LanNode.Message message : rows) availableKeys.add(MainActivity.messageKey(message));
        a.messageMarks.retainAll(availableKeys);
        a.updateMessageSelection();

        StringBuilder fingerprint = new StringBuilder(a.selected);
        List<SendPreparationQueue.Preparation> preparing =
                a.service == null || a.archiveAnchor != null
                        ? Collections.emptyList()
                        : a.service.preparing(a.selected);
        for (SendPreparationQueue.Preparation item : preparing) {
            fingerprint.append('\0').append(item.id).append('\0').append(item.state);
        }

        ChatStore.Conversation conversation = a.conversation(a.selected);
        refreshAvatarDrawables(conversation);

        Map<String, String> rowSignatures = new HashMap<>();
        fingerprint.append(dayKey(System.currentTimeMillis()));
        for (LanNode.Message message : rows) {
            String signature = buildRowSignature(message);
            rowSignatures.put(MainActivity.messageKey(message), signature);
            fingerprint.append('\0').append(signature);
        }

        boolean newOutgoing = !a.historySignature.isEmpty()
                && rows.stream().anyMatch(m -> m.outgoing && !a.displayedOutgoing.contains(m.number));
        if (fingerprint.toString().equals(a.historySignature)) {
            a.transfersChanged();
            if (a.pendingMessageLocation != null) {
                positionBeforeDraw(false, a.scroll.getScrollY());
            } else if (a.forceLatest) {
                a.forceLatest = false;
                scrollToLatest();
            }
            return;
        }

        a.fileProgressViews.clear();
        a.progressPeer = a.selected;
        int previousY = a.scroll.getScrollY();
        boolean bottom = a.scroll.getChildAt(0).getHeight() - previousY - a.scroll.getHeight() < a.dp(100);
        boolean first = a.historySignature.isEmpty();
        if (!first && !bottom && a.archiveAnchor == null) {
            int tail = -1;
            for (int i = rows.size() - 1; i >= 0; i--) {
                LanNode.Message m = rows.get(i);
                boolean known = m.outgoing ? a.displayedOutgoing.contains(m.number)
                        : displayedIncoming.contains(m.number);
                if (known) {
                    tail = i;
                    break;
                }
            }
            for (int i = tail + 1; i < rows.size(); i++) {
                LanNode.Message m = rows.get(i);
                if (!m.outgoing && !displayedIncoming.contains(m.number)
                        && (tail >= 0 || m.time >= latestDisplayedTime)) {
                    unseenIncoming++;
                }
            }
        }
        a.displayedOutgoing.clear();
        displayedIncoming.clear();
        latestDisplayedTime = Long.MIN_VALUE;
        for (LanNode.Message m : rows) {
            if (m.outgoing) a.displayedOutgoing.add(m.number);
            else displayedIncoming.add(m.number);
            if (m.time > latestDisplayedTime) latestDisplayedTime = m.time;
        }
        a.historySignature = fingerprint.toString();
        a.messageViews.clear();
        a.messageAvatarViews.clear();

        List<View> children = new ArrayList<>();
        Map<String, ChatRow> nextRows = new HashMap<>();
        Map<String, TextView> dates = collectDateViews();
        int maxWidth = computeMaxBubbleWidth();
        int avatarGap = a.dp(6);
        String lastDate = "";
        int previewCount = 0;
        float density = a.getResources().getDisplayMetrics().density;
        final String cardPeer = a.selected;
        final int cardGeneration = a.editorGeneration;

        for (int index = 0; index < rows.size(); index++) {
            final LanNode.Message m = rows.get(index);
            LanNode.Message next = index + 1 < rows.size() ? rows.get(index + 1) : null;
            String date = dayKey(m.time);
            boolean newDay = !date.equals(lastDate);
            if (newDay) {
                children.add(buildDateChip(dates, date, m.time, lastDate.isEmpty()));
                lastDate = date;
            }
            // 与 Windows 一致：同侧且相隔 5 分钟内的消息成组，组内间距收紧，只有组尾带尾巴。
            boolean groupFirst = newDay || !continues(rows.get(index - 1), m);
            boolean groupLast = next == null || !continues(m, next) || !dayKey(next.time).equals(date);
            String key = MainActivity.messageKey(m);
            String rowSignature = rowSignatures.get(key) + "\0" + maxWidth + "/" + groupFirst + "/"
                    + groupLast + "/" + Math.max(0, 24 - previewCount);
            ChatRow cached = a.chatRows.get(key);
            if (cached != null && rowSignature.equals(cached.signature)) {
                children.add(cached.row);
                nextRows.put(key, cached);
                a.messageViews.put(key, cached.bubble);
                a.messageAvatarViews.add(cached.portrait);
                a.fileProgressViews.addAll(cached.progress);
                previewCount += cached.previews;
                continue;
            }
            ChatRow built = buildMessageRow(
                    m, conversation, rowSignature, maxWidth, avatarGap,
                    groupFirst, groupLast, previewCount, density, cardPeer, cardGeneration);
            previewCount += built.previews;
            children.add(built.row);
            nextRows.put(key, built);
        }

        appendPreparationRows(preparing, children, maxWidth, density);
        reconcileMessageChildren(children);
        a.chatRows.clear();
        a.chatRows.putAll(nextRows);
        a.updateMessageSelection();

        boolean latest = first || bottom || newOutgoing || a.forceLatest;
        a.forceLatest = false;
        if (a.themeScrollPosition != null) {
            previousY = a.themeScrollPosition;
            latest = false;
            a.themeScrollPosition = null;
        }
        if (latest) unseenIncoming = 0;
        positionBeforeDraw(latest, previousY);
    }

    private void refreshAvatarDrawables(ChatStore.Conversation conversation) {
        SharedPreferences prefs = a.getSharedPreferences("settings", MainActivity.MODE_PRIVATE);
        String ownIdentity = "device:" + prefs.getString("device_id", "");
        String ownAvatar = prefs.getString("avatar", "default");
        String peerAvatar = conversation == null ? null : conversation.peer.avatar;
        String avatarSignature = a.selected + "\u0001" + peerAvatar + "\u0001" + ownIdentity + "\u0001" + ownAvatar;
        if (!avatarSignature.equals(a.messageAvatarSignature)) {
            // 每个会话只复用两张头像；资料变化不重建气泡，也不改变滚动位置。
            a.incomingMessageAvatar = new AvatarDrawable(
                    a, a.selected, false, a.dp(2), a.SURFACE, a.ONLINE, peerAvatar);
            a.outgoingMessageAvatar = new AvatarDrawable(
                    a, ownIdentity, false, a.dp(2), a.SURFACE, a.ONLINE, ownAvatar);
            a.messageAvatarSignature = avatarSignature;
            for (View avatar : a.messageAvatarViews) avatar.invalidate();
        }
    }

    private String buildRowSignature(LanNode.Message message) {
        StringBuilder value = new StringBuilder(MainActivity.messageKey(message))
                .append('\0').append(message.state)
                .append('\0').append(message.text)
                .append('\0').append(message.time)
                .append('\0').append(message.replyPacket).append('/').append(message.replyOutgoing)
                .append('\0').append(message.replySender)
                .append('\0').append(message.replyPreview);
        for (Protocol.Attachment file : message.files) {
            String fileKey = ChatService.fileKey(a.selected, message.number, file.id, message.outgoing);
            int[] box = a.chatMedia.get(fileKey);
            value.append('\0').append(file.id)
                    .append('\0').append(file.name)
                    .append('\0').append(file.size)
                    .append('\0').append(a.chatFiles.get(fileKey))
                    .append('\0').append(a.unavailableChatFiles.contains(fileKey))
                    .append('\0').append(box == null ? "" : box[0] + "x" + box[1]);
        }
        return value.toString();
    }

    private Map<String, TextView> collectDateViews() {
        Map<String, TextView> dates = new HashMap<>();
        for (int i = 0; i < a.messages.getChildCount(); i++) {
            View child = a.messages.getChildAt(i);
            if (child instanceof TextView && child.getTag() instanceof String) {
                dates.put((String) child.getTag(), (TextView) child);
            }
        }
        return dates;
    }

    private int computeMaxBubbleWidth() {
        int viewport = a.scroll.getWidth() > 0
                ? a.scroll.getWidth()
                : a.getResources().getDisplayMetrics().widthPixels;
        int avatarSlot = a.dp(48) + a.dp(6);
        int rowWidth = viewport - a.dp(8);
        return Math.max(a.dp(120), Math.min(a.dp(540), rowWidth - avatarSlot * 2));
    }

    private TextView buildDateChip(Map<String, TextView> dates, String date, long time, boolean firstDay) {
        TextView day = dates.get(date);
        String label = dayLabel(time);
        if (day == null) {
            day = a.text(label, 12, Color.WHITE);
            day.setTag(date);
            day.setGravity(Gravity.CENTER);
            day.setPadding(a.dp(10), a.dp(3), a.dp(10), a.dp(3));
            day.setBackground(a.shape(a.serviceFill(), 99));
        } else if (!label.contentEquals(day.getText())) {
            day.setText(label);
        }
        int topMargin = a.dp(firstDay ? 0 : 6);
        if (day.getLayoutParams() == null
                || ((LinearLayout.LayoutParams) day.getLayoutParams()).topMargin != topMargin) {
            LinearLayout.LayoutParams d = new LinearLayout.LayoutParams(-2, -2);
            d.gravity = Gravity.CENTER_HORIZONTAL;
            d.topMargin = topMargin;
            d.bottomMargin = a.dp(10);
            day.setLayoutParams(d);
        }
        return day;
    }

    private ChatRow buildMessageRow(
            final LanNode.Message m,
            ChatStore.Conversation conversation,
            String rowSignature,
            int maxWidth,
            int avatarGap,
            boolean groupFirst,
            boolean groupLast,
            int previewCount,
            float density,
            final String cardPeer,
            final int cardGeneration) {
        ChatRow built = new ChatRow();
        built.signature = rowSignature;
        int firstProgress = a.fileProgressViews.size();
        int firstPreview = previewCount;

        LinearLayout messageRow = a.row();
        messageRow.setGravity((m.outgoing ? Gravity.END : Gravity.START) | Gravity.BOTTOM);
        messageRow.setPadding(a.dp(4), 0, a.dp(4), 0);
        messageRow.setClipToPadding(false);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, -2);
        rp.bottomMargin = a.dp(groupLast ? 10 : 3);
        messageRow.setLayoutParams(rp);

        View portrait = buildPortrait(m, conversation, cardPeer, cardGeneration);
        a.messageAvatarViews.add(portrait);
        LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(a.dp(48), a.dp(48));
        ap.bottomMargin = -a.dp(2);
        if (!m.outgoing) {
            ap.rightMargin = avatarGap;
            messageRow.addView(portrait, ap);
        } else {
            ap.leftMargin = avatarGap;
        }

        final TextView[] menuStamp = {null};
        final TextView[] messageText = {null};
        final LanNode.Peer messageSource = conversation == null ? null : conversation.peer;
        LinearLayout bubble = createBubbleContainer(m, menuStamp, cardPeer, cardGeneration);
        a.messageViews.put(MainActivity.messageKey(m), bubble);
        bubble.setBackground(new BubbleDrawable(
                m.outgoing ? a.outgoingColor() : a.SURFACE, a.bubbleShadow(), density,
                m.outgoing, groupFirst, groupLast));

        boolean retryRow = m.canRetry() && !LanNode.Message.WAITING_TEXT.equals(m.state);
        boolean solo = m.replyPacket == 0
                && m.text.isEmpty()
                && m.files.size() == 1
                && !retryRow
                && (m.outgoing || conversation != null)
                && previewCount < 24;
        if (solo) {
            Protocol.Attachment file = m.files.get(0);
            solo = MediaPreview.supported(file.name)
                    && a.chatFiles.get(ChatService.fileKey(cardPeer, m.number, file.id, m.outgoing)) != null;
        }
        int mediaInset = a.dp(3);
        int tail = a.dp(7);
        if (solo) {
            bubble.setPadding(
                    mediaInset + (m.outgoing ? 0 : tail),
                    mediaInset,
                    mediaInset + (m.outgoing ? tail : 0),
                    mediaInset + a.dp(1));
        } else {
            bubble.setPadding(a.dp(m.outgoing ? 14 : 21), a.dp(8), a.dp(m.outgoing ? 21 : 14), 0);
        }
        messageRow.addView(bubble, new LinearLayout.LayoutParams(-2, -2));
        if (m.outgoing) messageRow.addView(portrait, ap);

        if (m.replyPacket > 0) addReplyQuote(bubble, m, maxWidth, cardPeer, cardGeneration);
        if (!m.text.isEmpty()) {
            messageText[0] = addMessageText(bubble, m, messageSource, maxWidth, cardPeer, cardGeneration);
        }

        FrameLayout soloFrame = null;
        for (int fileIndex = 0; fileIndex < m.files.size(); fileIndex++) {
            Protocol.Attachment f = m.files.get(fileIndex);
            String fileKey = ChatService.fileKey(cardPeer, m.number, f.id, m.outgoing);
            Uri uri = a.chatFiles.get(fileKey);
            Runnable actions = m.outgoing
                    ? () -> a.fileActionsUi.sentFileActions(
                            uri, f.name, m, conversation == null ? null : conversation.peer, f.id)
                    : conversation == null
                            ? () -> a.fileActionsUi.copyText("文件名", f.name)
                            : () -> a.fileActionsUi.fileActions(conversation.peer, m.number, f);
            Runnable tap = !m.outgoing && conversation != null && uri == null
                    ? () -> a.fileActionsUi.fileInvite(conversation.peer, m.number, f)
                    : actions;
            Runnable longActions = () -> {
                if (cardPeer.equals(a.selected) && cardGeneration == a.editorGeneration) {
                    a.messageActionsUi.showMessagePopup(m, messageSource, bubble, null, f.id, null);
                }
            };
            int gap = bubble.getChildCount() == 0 ? 0 : a.dp(fileIndex == 0 ? 6 : 4);
            if (uri != null
                    && (m.outgoing || conversation != null)
                    && MediaPreview.supported(f.name)
                    && previewCount++ < 24) {
                FrameLayout frame = a.cardUi.addMediaPreview(
                        bubble, m, f, conversation, uri, fileKey, solo, groupFirst,
                        maxWidth, mediaInset, tail, gap, density, actions, longActions);
                if (solo) soloFrame = frame;
            } else {
                a.cardUi.addFileCard(
                        bubble, m, f, conversation, uri,
                        Math.min(a.dp(250), maxWidth - a.dp(35)), gap, tap, longActions);
            }
        }

        if (m.files.size() > 1) a.cardUi.addMultiFileTotal(bubble, m, conversation, maxWidth, cardPeer);
        if (retryRow) a.cardUi.addRetryRow(bubble, m, conversation);

        TextView stamp = a.cardUi.addTimestampRow(bubble, m, solo, soloFrame, maxWidth);
        menuStamp[0] = stamp;
        final LanNode.Peer source = conversation == null ? null : conversation.peer;
        bubble.setOnLongClickListener(v -> {
            if (cardPeer.equals(a.selected) && cardGeneration == a.editorGeneration) {
                if (a.selectingMessages) {
                    a.messageActionsUi.toggleMessage(m);
                } else if (messageText[0] != null) {
                    TextView text = messageText[0];
                    text.requestFocus();
                    text.performLongClick();
                    text.post(() -> {
                        if (cardPeer.equals(a.selected)
                                && cardGeneration == a.editorGeneration
                                && a.messageActionPopup == null) {
                            a.messageActionsUi.showMessagePopup(
                                    m, source, bubble, text, null, a.selectionMode);
                        }
                    });
                } else {
                    a.messageActionsUi.showMessagePopup(m, source, bubble, null, null, null);
                }
            }
            return true;
        });
        stamp.append("  ···");
        stamp.setContentDescription("消息操作：复制、转发、引用、删除、删除文件、多选");
        stamp.setMinHeight(a.dp(solo ? 36 : m.files.isEmpty() ? 40 : 32));
        stamp.setOnClickListener(v -> {
            if (source != null) a.messageActionsUi.messageActions(m, source);
        });

        built.row = messageRow;
        built.bubble = bubble;
        built.portrait = portrait;
        built.previews = previewCount - firstPreview;
        built.progress.addAll(a.fileProgressViews.subList(firstProgress, a.fileProgressViews.size()));
        return built;
    }

    private View buildPortrait(
            final LanNode.Message m,
            ChatStore.Conversation conversation,
            final String cardPeer,
            final int cardGeneration) {
        View portrait = new View(a) {
            @Override protected void onDraw(Canvas canvas) {
                super.onDraw(canvas);
                AvatarDrawable image = m.outgoing ? a.outgoingMessageAvatar : a.incomingMessageAvatar;
                image.setBounds(0, 0, getWidth(), getHeight());
                image.draw(canvas);
            }
        };
        portrait.setContentDescription(
                m.outgoing ? "我的资料" : (conversation == null ? "联系人" : conversation.displayName()) + "的资料");
        portrait.setFocusable(true);
        portrait.setBackground(new RippleDrawable(
                ColorStateList.valueOf(a.accentSoftColor()), null, a.shape(Color.WHITE, 24)));
        portrait.setOnClickListener(v -> {
            if (!cardPeer.equals(a.selected) || cardGeneration != a.editorGeneration) return;
            if (m.outgoing) {
                a.settingsUi.settings();
            } else {
                ChatStore.Conversation contact = a.conversation(cardPeer);
                if (contact != null) a.navigationMenusUi.showContactProfile(contact);
            }
        });
        return portrait;
    }

    private LinearLayout createBubbleContainer(
            final LanNode.Message m,
            final TextView[] menuStamp,
            final String cardPeer,
            final int cardGeneration) {
        LinearLayout bubble = new LinearLayout(a) {
            private boolean cardTouch;

            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                // 整个手势固定路由，空白时间行交给卡片处理长按；滚动取消仍走原生触摸语义。
                Rect menu = new Rect();
                TextView target = menuStamp[0];
                boolean isRow = target != null && target.getParent() == this;
                if (isRow) {
                    target.getHitRect(menu);
                    menu.left = Math.max(menu.left, menu.right - a.dp(48));
                } else if (target != null && target.getWidth() > 0) {
                    // 图片上的时间胶囊整块可点；坐标转换后仍可在多选模式打开消息菜单。
                    menu.set(0, 0, target.getWidth(), target.getHeight());
                    offsetDescendantRectToMyCoords(target, menu);
                }
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    boolean stampBlank = isRow
                            && event.getY() >= target.getTop()
                            && !menu.contains((int) event.getX(), (int) event.getY());
                    cardTouch = (a.selectingMessages || stampBlank)
                            && !menu.contains((int) event.getX(), (int) event.getY());
                }
                if (cardTouch) {
                    boolean handled = onTouchEvent(event);
                    if (event.getActionMasked() == MotionEvent.ACTION_UP
                            || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                        cardTouch = false;
                    }
                    return handled;
                }
                return super.dispatchTouchEvent(event);
            }

            @Override public boolean performClick() {
                boolean handled = super.performClick();
                if (!cardPeer.equals(a.selected) || cardGeneration != a.editorGeneration) return handled;
                if (a.selectingMessages) {
                    a.messageActionsUi.toggleMessage(m);
                    return true;
                }
                return handled;
            }
        };
        bubble.setOrientation(LinearLayout.VERTICAL);
        bubble.setClickable(true);
        bubble.setContentDescription("消息：" + m.text);
        return bubble;
    }

    private void addReplyQuote(
            LinearLayout bubble, LanNode.Message m, int maxWidth, String cardPeer, int cardGeneration) {
        LinearLayout quote = a.row();
        quote.setPadding(0, a.dp(4), 0, a.dp(6));
        View marker = new View(a);
        marker.setBackgroundColor(a.BLUE);
        quote.addView(marker, new LinearLayout.LayoutParams(a.dp(3), -1));
        TextView summary = a.text(
                (m.replySender == null ? "引用消息" : m.replySender) + "\n"
                        + (m.replyPreview == null ? "原消息未在本机历史中" : m.replyPreview),
                13, a.INK);
        summary.setPadding(a.dp(8), 0, 0, 0);
        summary.setMaxLines(2);
        summary.setMaxWidth(maxWidth - a.dp(40));
        summary.setEllipsize(TextUtils.TruncateAt.END);
        quote.addView(summary);
        quote.setContentDescription("定位引用消息");
        quote.setFocusable(true);
        quote.setOnClickListener(v -> {
            if (a.service == null || !cardPeer.equals(a.selected) || cardGeneration != a.editorGeneration) {
                return;
            }
            ChatService source = a.service;
            source.findMessage(cardPeer, m.replyPacket, m.replyOutgoing, original -> {
                if (a.service != source
                        || !cardPeer.equals(a.selected)
                        || cardGeneration != a.editorGeneration) {
                    return;
                }
                if (original == null) a.error("原消息已删除或未在本机历史中");
                else locateHistoryMessage(cardPeer, original);
            });
        });
        bubble.addView(quote);
    }

    private TextView addMessageText(
            LinearLayout bubble,
            LanNode.Message m,
            LanNode.Peer messageSource,
            int maxWidth,
            String cardPeer,
            int cardGeneration) {
        String normalized = MessageText.normalizeLineBreaks(m.text);
        String preview = MessageText.preview(normalized);
        TextView content = a.text(preview, a.messageSize(), a.INK);
        a.selectableMessage(content, m, messageSource, bubble, cardPeer, cardGeneration);
        MessageLinks.apply(content, a.BLUE);
        content.setMaxWidth(maxWidth - a.dp(35));
        content.setLineSpacing(a.dp(3), 1);
        bubble.addView(content);
        if (!preview.equals(normalized)) {
            TextView more = a.text("查看全文", 14, a.BLUE);
            more.setMinHeight(a.dp(44));
            more.setGravity(Gravity.CENTER_VERTICAL);
            more.setFocusable(true);
            more.setOnClickListener(v -> a.messageActionsUi.showFullText(m.text));
            bubble.addView(more);
        }
        return content;
    }

    private void appendPreparationRows(
            List<SendPreparationQueue.Preparation> preparing,
            List<View> children,
            int maxWidth,
            float density) {
        Set<String> preparationKeys = new HashSet<>();
        for (SendPreparationQueue.Preparation item : preparing) {
            preparationKeys.add(item.id);
            LinearLayout preparation = a.preparationRows.get(item.id);
            if (preparation == null) {
                preparation = a.row();
                preparation.setGravity(Gravity.END);
                preparation.setPadding(a.dp(4), 0, a.dp(4), 0);
                preparation.setTag("preparation:" + item.id);
                LinearLayout.LayoutParams spacing = new LinearLayout.LayoutParams(-1, -2);
                spacing.bottomMargin = a.dp(10);
                preparation.setLayoutParams(spacing);
                LinearLayout card = a.column();
                card.setPadding(a.dp(14), a.dp(12), a.dp(21), a.dp(12));
                card.setBackground(new BubbleDrawable(a.outgoingColor(), density, true));
                preparation.addView(card, new LinearLayout.LayoutParams(maxWidth, -2));
                TextView name = a.text(item.title, 15, a.INK);
                name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
                name.setSingleLine();
                name.setEllipsize(TextUtils.TruncateAt.END);
                name.setTag("preparation-name");
                card.addView(name);
                TextView status = a.text("", 13, a.outgoingMeta());
                status.setTag("preparation-status");
                status.setMaxLines(2);
                status.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams detail = new LinearLayout.LayoutParams(-1, -2);
                detail.topMargin = a.dp(4);
                card.addView(status, detail);
                Button resume = a.button("继续剩余", false);
                resume.setTag("preparation-resume");
                LinearLayout.LayoutParams resumeParams = new LinearLayout.LayoutParams(-2, -2);
                resumeParams.gravity = Gravity.END;
                card.addView(resume, resumeParams);
                Button cancel = a.button("取消发送", false);
                cancel.setTag("preparation-cancel");
                cancel.setMinWidth(0);
                cancel.setMinimumWidth(0);
                cancel.setMinHeight(a.dp(32));
                cancel.setMinimumHeight(a.dp(32));
                cancel.setPadding(a.dp(10), a.dp(4), a.dp(10), a.dp(4));
                LinearLayout.LayoutParams action = new LinearLayout.LayoutParams(-2, -2);
                action.gravity = Gravity.END;
                action.topMargin = a.dp(8);
                card.addView(cancel, action);
                a.preparationRows.put(item.id, preparation);
            }
            LinearLayout card = (LinearLayout) preparation.getChildAt(0);
            card.getLayoutParams().width = maxWidth;
            ((TextView) card.findViewWithTag("preparation-name")).setText(item.title);
            ((TextView) card.findViewWithTag("preparation-status")).setText(item.state);
            View resume = card.findViewWithTag("preparation-resume");
            resume.setVisibility(item.awaitingContinue ? View.VISIBLE : View.GONE);
            resume.setOnClickListener(view -> {
                if (a.service != null) a.service.preparations.continueRemaining(item);
            });
            card.findViewWithTag("preparation-cancel").setOnClickListener(view -> {
                if (a.service != null) a.service.cancelPreparation(item.id);
            });
            children.add(preparation);
        }
        a.preparationRows.keySet().retainAll(preparationKeys);
    }

    private void reconcileMessageChildren(List<View> children) {
        // 只移除或插入实际变化的行，保留其余文本布局、选区和已解码媒体。
        Set<View> retained = new HashSet<>(children);
        for (int i = a.messages.getChildCount() - 1; i >= 0; i--) {
            if (!retained.contains(a.messages.getChildAt(i))) a.messages.removeViewAt(i);
        }
        for (int i = 0; i < children.size(); i++) {
            View child = children.get(i);
            if (a.messages.getChildAt(i) == child) continue;
            if (child.getParent() == a.messages) a.messages.removeView(child);
            a.messages.addView(child, i);
        }
    }

    void scrollToLatest() {
        positionBeforeDraw(true, 0);
    }

    static String dayKey(long time) {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(new Date(time));
    }

    // 日期胶囊文案与 Windows 相同：今天、昨天，其余显示月日，跨年时带年份。
    static String dayLabel(long time) {
        Calendar now = Calendar.getInstance();
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(time);
        String key = dayKey(time);
        if (key.equals(dayKey(now.getTimeInMillis()))) return "今天";
        int year = now.get(Calendar.YEAR);
        now.add(Calendar.DAY_OF_MONTH, -1);
        if (key.equals(dayKey(now.getTimeInMillis()))) return "昨天";
        String fmt = day.get(Calendar.YEAR) == year ? "M月d日" : "yyyy年M月d日";
        return new SimpleDateFormat(fmt, Locale.CHINA).format(new Date(time));
    }

    static boolean continues(LanNode.Message previous, LanNode.Message next) {
        long gap = next.time - previous.time;
        return previous.outgoing == next.outgoing && gap > -60000 && gap < 300000;
    }

    void locateHistoryMessage(String peer, LanNode.Message message) {
        if (!a.selected.equals(peer)) a.open(peer);
        a.finishSelection();
        a.messageActionsUi.endMessageSelection();
        a.forceLatest = false;
        a.pendingMessageLocation = MainActivity.messageKey(message);
        if (a.archiveAnchor != null || !a.messageViews.containsKey(a.pendingMessageLocation)) {
            a.archiveAnchor = message;
        }
        a.historyAppliedVersion = ++a.historyRequestVersion;
        a.changed();
    }

    void positionBeforeDraw(boolean latest, int previousY) {
        final ScrollView target = a.scroll;
        final String peer = a.selected;
        if (target == null) return;
        final long version = ++a.scrollPositionVersion;
        // post 不保证在布局后执行；在首帧绘制前定位，避免先展示顶部再跳到末尾。
        target.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                if (target.getViewTreeObserver().isAlive()) {
                    target.getViewTreeObserver().removeOnPreDrawListener(this);
                }
                if (!a.isDestroyed()
                        && a.scroll == target
                        && a.selected.equals(peer)
                        && version == a.scrollPositionVersion) {
                    if (a.pendingMessageLocation != null) {
                        String key = a.pendingMessageLocation;
                        a.pendingMessageLocation = null;
                        View message = a.messageViews.get(key);
                        if (message == null) {
                            a.error("该消息已删除或不在当前可加载的聊天记录中。");
                            return true;
                        }
                        Rect bounds = new Rect(0, 0, message.getWidth(), message.getHeight());
                        a.messages.offsetDescendantRectToMyCoords(message, bounds);
                        int available = target.getHeight() - target.getPaddingTop() - target.getPaddingBottom();
                        int offset = Math.max(
                                a.dp(12),
                                (available - Math.min(bounds.height(), available - a.dp(24))) / 2);
                        target.scrollTo(0, a.messages.getTop() + bounds.top - offset);
                        a.messageActionsUi.highlightLocatedMessage(key);
                    } else {
                        target.scrollTo(0, latest ? target.getChildAt(0).getHeight() : previousY);
                        if (latest) unseenIncoming = 0;
                    }
                    updateScrollToBottom();
                }
                return true;
            }
        });
        target.invalidate();
    }

    void updateScrollToBottom() {
        if (a.scroll == null || a.scrollToBottom == null) return;
        int contentHeight = a.scroll.getChildCount() == 0 ? 0 : a.scroll.getChildAt(0).getHeight();
        int viewportHeight = a.scroll.getHeight();
        int maxScroll = Math.max(0, contentHeight - viewportHeight);
        int remaining = Math.max(0, maxScroll - a.scroll.getScrollY());
        if (viewportHeight > 0
                && contentHeight > 0
                && !a.historySignature.isEmpty()
                && a.themeScrollPosition == null
                && remaining < a.dp(24)) {
            unseenIncoming = 0;
        }
        int threshold = unseenIncoming > 0 ? a.dp(120) : Math.max(a.dp(120), viewportHeight / 2);
        boolean show = viewportHeight > 0 && maxScroll > 0 && remaining > threshold;
        a.scrollToBottom.setUnseenCount(unseenIncoming);
        a.scrollToBottom.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
    }

    void jumpToBottom() {
        if (a.scroll == null || a.scroll.getChildCount() == 0) return;
        unseenIncoming = 0;
        if (a.archiveAnchor != null) {
            a.forceLatest = true;
            a.changed();
            return;
        }
        int maxScroll = Math.max(0, a.scroll.getChildAt(0).getHeight() - a.scroll.getHeight());
        if (a.deferredChatRows != null) a.forceLatest = true;
        a.scroll.smoothScrollTo(0, maxScroll);
        updateScrollToBottom();
    }
}
