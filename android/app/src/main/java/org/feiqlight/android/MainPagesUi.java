package org.feiqlight.android;

import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.Layout;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;

/** 负责主界面顶栏、多选栏、会话列表页、聊天骨架/输入区与 onActivityResult 调度。 */
final class MainPagesUi {
    private final MainActivity a;

    MainPagesUi(MainActivity activity) {
        this.a = activity;
    }

    void renderPage() {
        boolean preserveState = a.themeScrollPosition != null;
        int start = a.editor == null ? -1 : a.editor.getSelectionStart();
        int end = a.editor == null ? -1 : a.editor.getSelectionEnd();
        boolean focused = a.editor != null && a.editor.hasFocus();
        String query = a.search == null ? "" : a.search.getText().toString();
        // 主题重排必须在发起历史查询之前保留定位，否则会悄悄换成最新一页。
        a.messageActionsUi.cancelLocatedHighlight(true);
        a.messageListUi.resetScrollTracking(preserveState);
        if (!preserveState) {
            a.pendingMessageLocation = null;
            a.archiveAnchor = null;
            a.selectingMessages = false;
            a.messageMarks.clear();
        }
        a.messageViews.clear();
        a.messageRows.clear();
        a.messageAvatarViews.clear();
        a.messageAvatarSignature = "";
        a.messageSelectionBar = null;
        a.closeHistory();
        a.chatRows.clear();
        a.chatFiles.clear();
        a.unavailableChatFiles.clear();
        a.chatMedia.clear();
        a.chatFileProgress.clear();
        a.fileProgressViews.clear();
        a.deferredChatRows = null;
        a.chatLoading = false;
        a.chatReloadPending = false;
        a.chatLoadGeneration++;
        a.chatUpdates.removeCallbacksAndMessages(null);
        a.chatProgressPending = false;
        a.historyAppliedVersion = ++a.historyRequestVersion;
        a.finishSelection();
        a.applyTheme();
        a.historySignature = "";
        a.displayedOutgoing.clear();
        a.forceLatest = false;
        a.editor = null;
        a.search = null;
        a.messages = null;
        a.scrollToBottom = null;
        a.list = null;
        a.chatAvatar = null;
        a.ownAvatar = null;
        a.sendStatus = null;
        a.replyBar = null;
        a.replyLabel = null;
        a.sendButton = null;

        a.root = a.column();
        a.root.setBackgroundColor(a.SURFACE);
        a.setContentView(a.root);
        SystemBars.apply(a.getWindow(), a.SURFACE, a.isDarkTheme());
        a.root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                view.setPadding(i.left, i.top, i.right, i.bottom);
            } else {
                view.setPadding(
                        insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        a.root.requestApplyInsets();

        buildToolbar();
        View line = new View(a);
        line.setBackgroundColor(a.LINE);
        a.root.addView(line, new LinearLayout.LayoutParams(-1, a.dp(1)));
        if (!a.selected.isEmpty()) buildSelectionBar();
        a.body = a.column();
        a.root.addView(a.body, new LinearLayout.LayoutParams(-1, 0, 1));
        if (a.selected.isEmpty()) renderList();
        else renderChat();
        if (preserveState && a.editor != null && start >= 0 && end >= 0) {
            int length = a.editor.length();
            a.editor.setSelection(Math.min(start, length), Math.min(end, length));
            if (focused) a.editor.requestFocus();
        }
        if (a.search != null && !query.isEmpty()) a.search.setText(query);
        a.changed();
    }

    LinearLayout conversationChoice(ChatStore.Conversation c, boolean online) {
        LinearLayout item = a.row();
        item.setMinimumHeight(a.dp(72));
        item.setPadding(a.dp(4), a.dp(6), a.dp(10), a.dp(6));
        item.setBackground(new RippleDrawable(
                ColorStateList.valueOf(a.accentSoftColor()), a.shape(a.SURFACE, MainActivity.CONTROL_RADIUS), null));
        item.setFocusable(true);
        TextView avatar = a.text("", 19, Color.WHITE);
        avatar.setGravity(Gravity.CENTER);
        bindAvatar(avatar, c.peer.id(), c.displayName(), online, c.peer.avatar);
        item.addView(avatar, new LinearLayout.LayoutParams(a.dp(56), a.dp(56)));
        LinearLayout identity = a.column();
        LinearLayout.LayoutParams slot = a.weight();
        slot.leftMargin = a.dp(10);
        item.addView(identity, slot);
        TextView name = a.text(c.displayName(), 16, a.INK);
        name.setSingleLine();
        name.setEllipsize(c.duplicateName ? TextUtils.TruncateAt.MIDDLE : TextUtils.TruncateAt.END);
        identity.addView(name, new LinearLayout.LayoutParams(-1, -2));
        TextView address = a.text(c.peer.endpoint.getAddress().getHostAddress() + ":" + c.peer.endpoint.getPort(),
                12, a.MUTED);
        address.setSingleLine();
        address.setEllipsize(TextUtils.TruncateAt.END);
        address.setPadding(0, a.dp(4), 0, 0);
        identity.addView(address, new LinearLayout.LayoutParams(-1, -2));
        return item;
    }

    void bindAvatar(TextView avatar, String id, String name, boolean online, String value) {
        String selectedAvatar = Protocol.normalizeAvatar(value);
        EmojiAvatars avatars = EmojiAvatars.get(a);
        int index = selectedAvatar != null && selectedAvatar.startsWith("builtin:")
                ? Integer.parseInt(selectedAvatar.substring(8)) : avatars.index(id);
        avatar.setText("");
        avatar.setContentDescription(name + "，"
                + (selectedAvatar != null && selectedAvatar.startsWith("image:")
                        ? "自选图片" : avatars.description(index))
                + "，" + (online ? "在线" : "离线"));
        if (avatar.getBackground() instanceof AvatarDrawable
                && ((AvatarDrawable) avatar.getBackground()).avatarIndex() == index
                && Objects.equals(((AvatarDrawable) avatar.getBackground()).avatarValue(), selectedAvatar)) {
            ((AvatarDrawable) avatar.getBackground()).setOnline(online);
        } else {
            avatar.setBackground(new AvatarDrawable(a, id, online, a.dp(6), a.SURFACE, a.ONLINE, selectedAvatar));
        }
    }

    void buildToolbar() {
        a.toolbar = a.row();
        a.toolbar.setPadding(a.dp(8), 0, a.dp(8), 0);
        a.toolbar.setMinimumHeight(a.dp(64));
        a.root.addView(a.toolbar, new LinearLayout.LayoutParams(-1, -2));
        View menu;
        if (a.selected.isEmpty()) {
            SharedPreferences prefs = a.getSharedPreferences("settings", MainActivity.MODE_PRIVATE);
            a.ownAvatar = a.text("", 18, a.INK);
            a.bindAvatar(a.ownAvatar, "device:" + prefs.getString("device_id", ""),
                    "个人头像", false, prefs.getString("avatar", "default"));
            a.ownAvatar.setContentDescription("个人头像，打开菜单");
            a.ownAvatar.setFocusable(true);
            menu = a.ownAvatar;
        } else {
            menu = new IconButton(a, "back", "返回会话列表", a.MUTED);
        }
        a.toolbar.addView(menu, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        menu.setOnClickListener(v -> {
            if (a.selectingMessages) a.messageActionsUi.endMessageSelection();
            else if (a.selected.isEmpty()) a.navigationMenusUi.showMenu(v);
            else a.open("");
        });
        if (!a.selected.isEmpty()) {
            ChatStore.Conversation current = a.conversation(a.selected);
            String name = current == null ? "?" : current.displayName();
            TextView avatar = a.text("", 18, Color.WHITE);
            avatar.setGravity(Gravity.CENTER);
            a.bindAvatar(avatar, a.selected, name,
                    current != null && current.peer.online, current == null ? null : current.peer.avatar);
            a.chatAvatar = avatar;
            avatar.setOnClickListener(v -> {
                ChatStore.Conversation contact = a.conversation(a.selected);
                if (contact != null) a.navigationMenusUi.showContactProfile(contact);
            });
            LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(a.dp(54), a.dp(54));
            ap.leftMargin = -a.dp(6);
            ap.rightMargin = a.dp(4);
            a.toolbar.addView(avatar, ap);
        }
        LinearLayout headings = a.column();
        a.title = a.text("飞Q", 20, a.INK);
        a.title.setTypeface(null, Typeface.BOLD);
        a.subtitle = a.text("", 12, a.MUTED);
        a.title.setSingleLine();
        a.title.setEllipsize(TextUtils.TruncateAt.END);
        a.subtitle.setSingleLine();
        a.subtitle.setEllipsize(TextUtils.TruncateAt.END);
        if (a.selected.isEmpty()) {
            a.title.setVisibility(View.GONE);
            a.subtitle.setTextSize(15);
            headings.setPadding(a.dp(8), 0, 0, 0);
        }
        headings.addView(a.title);
        headings.addView(a.subtitle);
        a.toolbar.addView(headings, a.weight());

        if (a.selected.isEmpty()) {
            IconButton guest = new IconButton(a, "link", "临时浏览器传输", a.MUTED);
            a.toolbar.addView(guest, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
            guest.setOnClickListener(v -> a.guestSharingUi.showGuest());
        }
        // 主页与聊天页顶栏都有传输任务入口：主页默认「全部」，聊天页默认当前联系人。
        IconButton transfers = new IconButton(a, "transfer", "传输任务", a.MUTED);
        a.toolbar.addView(transfers, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        transfers.setOnClickListener(v -> {
            if (a.selected.isEmpty()) a.transferTasksUi.showTasks("");
            else a.transferTasksUi.showTasks("peer:" + a.selected);
        });
        if (!a.selected.isEmpty()) {
            IconButton history = new IconButton(a, "history", "聊天记录", a.MUTED);
            a.toolbar.addView(history, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
            history.setOnClickListener(v -> {
                ChatStore.Conversation c = a.conversation(a.selected);
                if (c != null) a.showHistory(c, "");
            });
        }
        IconButton action = new IconButton(
                a, a.selected.isEmpty() ? "add" : "more",
                a.selected.isEmpty() ? "手动添加联系人" : "会话菜单", a.MUTED);
        a.toolbar.addView(action, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        action.setOnClickListener(v -> {
            if (a.selected.isEmpty()) {
                a.navigationMenusUi.addPeer();
            } else {
                ChatStore.Conversation c = a.conversation(a.selected);
                if (c != null) a.navigationMenusUi.conversationMenu(c);
            }
        });
    }

    void buildSelectionBar() {
        a.messageSelectionBar = a.row();
        a.messageSelectionBar.setContentDescription("消息多选操作栏");
        a.messageSelectionBar.setPadding(a.dp(12), a.dp(4), a.dp(12), a.dp(4));
        a.messageSelectionBar.setVisibility(View.GONE);
        a.messageSelectionCount = a.text("已选 0 条", 14, a.INK);
        a.messageSelectionCount.setSingleLine();
        a.messageSelectionCount.setEllipsize(TextUtils.TruncateAt.END);
        a.messageSelectionBar.addView(a.messageSelectionCount, a.weight());
        Button all = a.button("全选", false);
        a.deleteSelectedFiles = a.button("删除文件", false);
        a.deleteSelectedFiles.setTextColor(0xffd24e54);
        a.deleteSelectedMessages = a.button("删除", false);
        a.deleteSelectedMessages.setTextColor(0xffd24e54);
        Button cancel = a.button("取消", false);
        for (Button button : new Button[]{all, a.deleteSelectedFiles, a.deleteSelectedMessages, cancel}) {
            button.setTextSize(13.5f);
            button.setPadding(a.dp(10), a.dp(4), a.dp(10), a.dp(4));
            button.setMinWidth(0);
            button.setMinimumWidth(0);
            button.setMinimumHeight(0);
            button.setMinHeight(a.dp(36));
            LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(-2, -2);
            gap.leftMargin = a.dp(6);
            a.messageSelectionBar.addView(button, gap);
        }
        all.setOnClickListener(v -> {
            a.messageMarks.clear();
            for (LanNode.Message message : a.messageRows) {
                a.messageMarks.add(MainActivity.messageKey(message));
            }
            a.updateMessageSelection();
        });
        cancel.setOnClickListener(v -> a.messageActionsUi.endMessageSelection());
        a.deleteSelectedMessages.setOnClickListener(v -> {
            List<LanNode.Message> selectedRows = new ArrayList<>();
            for (LanNode.Message message : a.messageRows) {
                if (a.messageMarks.contains(MainActivity.messageKey(message))) selectedRows.add(message);
            }
            a.messageActionsUi.requestDeleteMessages(selectedRows);
        });
        a.deleteSelectedFiles.setOnClickListener(v -> a.messageActionsUi.requestDeleteSelectedFiles());
        a.root.addView(a.messageSelectionBar, new LinearLayout.LayoutParams(-1, -2));
    }

    void renderList() {
        LinearLayout searchWrap = a.column();
        searchWrap.setPadding(a.dp(16), a.dp(10), a.dp(16), a.dp(10));
        a.body.addView(searchWrap);
        a.search = new EditText(a);
        a.fileActionsUi.configureInput(a.search);
        a.search.setSingleLine();
        a.search.setTextSize(15);
        a.search.setHint("搜索");
        a.search.setHintTextColor(a.MUTED);
        a.search.setTextColor(a.INK);
        a.search.setPadding(a.dp(12), a.dp(9), a.dp(14), a.dp(9));
        a.search.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        MenuIcon listSearchIcon = new MenuIcon(a, "搜索", a.MUTED);
        listSearchIcon.setBounds(0, 0, a.dp(18), a.dp(18));
        a.search.setCompoundDrawables(listSearchIcon, null, null, null);
        a.search.setCompoundDrawablePadding(a.dp(8));
        a.search.setContentDescription("搜索联系人或最近消息");
        searchWrap.addView(a.search, new LinearLayout.LayoutParams(-1, a.dp(46)));

        PullRefreshLayout content = new PullRefreshLayout(a, a.SURFACE, a.LINE, a.BLUE);
        a.body.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        a.list = new ListView(a);
        a.list.setDivider(null);
        a.list.setClipToPadding(false);
        a.list.setPadding(0, 0, 0, a.dp(12));
        a.adapter = new ConversationAdapter(a);
        a.list.setAdapter(a.adapter);
        content.addView(a.list, new FrameLayout.LayoutParams(-1, -1));
        a.empty = a.text("", 15, a.MUTED);
        a.empty.setGravity(Gravity.CENTER);
        a.empty.setPadding(a.dp(38), a.dp(24), a.dp(38), a.dp(24));
        a.empty.setLineSpacing(a.dp(8), 1);
        content.addView(a.empty, new FrameLayout.LayoutParams(-1, -1));
        a.list.setEmptyView(a.empty);
        ListView target = a.list;
        content.setTarget(() -> !target.canScrollVertically(-1));
        content.setOnRefresh(a::pullRefresh);
        content.setContentDescription("会话列表，下拉刷新");
        content.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, "刷新联系人"));
            }

            @Override public boolean performAccessibilityAction(View host, int action, Bundle args) {
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
                    a.pullRefresh();
                    return true;
                }
                return super.performAccessibilityAction(host, action, args);
            }
        });
        a.list.setOnItemClickListener((p, v, index, id) -> a.open(a.adapter.items.get(index).peer.id()));
        a.list.setOnItemLongClickListener((p, v, index, id) -> {
            a.navigationMenusUi.conversationMenu(a.adapter.items.get(index));
            return true;
        });

        GlobalSearchPanel globalSearch = new GlobalSearchPanel(a);
        a.body.addView(globalSearch, new LinearLayout.LayoutParams(-1, a.dp(230)));
        a.search.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }

            public void onTextChanged(CharSequence s, int start, int before, int count) {
                a.adapter.refresh();
                globalSearch.queryChanged(s.toString());
            }

            public void afterTextChanged(Editable e) { }
        });

        LinearLayout footer = a.column();
        a.connectionBar = footer;
        footer.setPadding(a.dp(20), a.dp(8), a.dp(20), a.dp(16));
        a.body.addView(footer);
        a.connect = a.button("连接", true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, a.dp(50));
        params.topMargin = a.dp(12);
        footer.addView(a.connect, params);
        a.connect.setOnClickListener(v -> {
            if (a.service != null && a.service.connectionActive()) a.service.refresh();
            else a.connectService();
        });
    }

    void renderChat() {
        a.body.setBackground(a.chatWallpaper());
        FrameLayout scrollContainer = new FrameLayout(a);
        a.scroll = new ChatScroll(a);
        a.scroll.setFillViewport(true);
        a.scroll.setClipToPadding(false);
        a.messages = a.column();
        a.messages.setClipChildren(false);
        a.messages.setPadding(0, a.dp(18), 0, a.dp(18));
        a.scroll.addView(a.messages, new ScrollView.LayoutParams(-1, -2));
        scrollContainer.addView(a.scroll, new FrameLayout.LayoutParams(-1, -1));

        a.scrollToBottom = new ScrollBottomButton(a);
        FrameLayout.LayoutParams jumpParams = new FrameLayout.LayoutParams(
                a.dp(52), a.dp(58), Gravity.END | Gravity.BOTTOM);
        jumpParams.rightMargin = a.dp(12);
        jumpParams.bottomMargin = a.dp(11);
        scrollContainer.addView(a.scrollToBottom, jumpParams);
        a.scrollToBottom.setOnClickListener(view -> a.messageListUi.jumpToBottom());
        a.body.addView(scrollContainer, new LinearLayout.LayoutParams(-1, 0, 1));

        a.returnToLatest = a.button("回到最新消息", false);
        a.returnToLatest.setTextSize(13.5f);
        a.returnToLatest.setTextColor(a.BLUE);
        a.returnToLatest.setMinimumHeight(0);
        a.returnToLatest.setMinHeight(a.dp(34));
        a.returnToLatest.setPadding(a.dp(16), a.dp(4), a.dp(16), a.dp(4));
        a.returnToLatest.setBackground(new RippleDrawable(
                ColorStateList.valueOf(a.accentSoftColor()), a.shape(a.outgoingColor(), 99), null));
        a.returnToLatest.setVisibility(View.GONE);
        LinearLayout.LayoutParams latestParams = new LinearLayout.LayoutParams(-2, -2);
        latestParams.gravity = Gravity.CENTER_HORIZONTAL;
        latestParams.topMargin = a.dp(6);
        latestParams.bottomMargin = a.dp(6);
        a.body.addView(a.returnToLatest, latestParams);
        a.returnToLatest.setOnClickListener(view -> {
            a.forceLatest = true;
            a.changed();
        });

        a.transferStatus = a.text("", 12, a.BLUE);
        a.transferStatus.setMaxLines(2);
        a.transferStatus.setEllipsize(TextUtils.TruncateAt.END);
        a.transferStatus.setPadding(a.dp(16), a.dp(8), a.dp(16), a.dp(8));
        a.transferStatus.setBackgroundColor(a.SURFACE);
        a.transferStatus.setOnClickListener(v -> {
            if (a.service != null && a.service.busy()) {
                a.fileActionsUi.confirm("文件传输", "取消当前任务？", "取消任务", () -> a.service.cancelTransfer());
            }
        });
        a.body.addView(a.transferStatus);

        a.sendStatus = a.text("正在发送…", 12, a.MUTED);
        a.sendStatus.setPadding(a.dp(16), a.dp(4), a.dp(16), a.dp(4));
        a.sendStatus.setBackgroundColor(a.SURFACE);
        a.sendStatus.setVisibility(View.GONE);
        a.sendStatus.setContentDescription("消息发送状态");
        a.body.addView(a.sendStatus);

        a.replyBar = a.row();
        a.replyBar.setPadding(a.dp(16), a.dp(4), a.dp(8), a.dp(4));
        a.replyBar.setGravity(Gravity.CENTER_VERTICAL);
        a.replyBar.setBackgroundColor(a.SURFACE);
        a.replyLabel = a.text("", 13, a.INK);
        a.replyLabel.setSingleLine();
        a.replyLabel.setEllipsize(TextUtils.TruncateAt.END);
        a.replyBar.addView(a.replyLabel, new LinearLayout.LayoutParams(0, -2, 1));
        IconButton cancelReply = new IconButton(a, "close", "取消引用回复", a.MUTED);
        a.replyBar.addView(cancelReply, new LinearLayout.LayoutParams(a.dp(48), a.dp(40)));
        String replyPeer = a.selected;
        cancelReply.setOnClickListener(v -> {
            if (a.service != null && replyPeer.equals(a.selected)) {
                a.service.setReply(replyPeer, null);
                a.messageActionsUi.updateReplyBar();
            }
        });
        a.body.addView(a.replyBar);
        a.messageActionsUi.updateReplyBar();

        buildComposer();
    }

    private void buildComposer() {
        LinearLayout composer = new LinearLayout(a) {
            @Override protected void onMeasure(int width, int height) {
                super.onMeasure(width, height);
                if (a.editor != null && a.editor.getParent() == this) {
                    int padding = a.editor.getCompoundPaddingTop() + a.editor.getCompoundPaddingBottom();
                    // Emoji 和字体回退会增高实际行框；用本次排版的前三行，避免截掉第三行文字。
                    Layout layout = a.editor.getLayout();
                    int textHeight = layout == null
                            ? a.editor.getLineHeight() * 3
                            : layout.getLineBottom(Math.min(3, layout.getLineCount()) - 1);
                    int natural = textHeight + padding;
                    int budget = View.MeasureSpec.getMode(height) == View.MeasureSpec.UNSPECIFIED
                            ? natural
                            : View.MeasureSpec.getSize(height) - getPaddingTop() - getPaddingBottom() - a.dp(48);
                    int limit = Math.min(natural, Math.max(a.editor.getLineHeight() + padding, budget));
                    if (a.editor.getMaxHeight() != limit) {
                        a.editor.setMaxHeight(limit);
                        super.onMeasure(width, height);
                    }
                }
            }
        };
        composer.setOrientation(LinearLayout.HORIZONTAL);
        composer.setGravity(Gravity.CENTER_VERTICAL);
        composer.setPadding(a.dp(4), a.dp(8), a.dp(8), a.dp(8));
        composer.setBackgroundColor(a.SURFACE);
        a.body.addView(composer);

        IconButton file = new IconButton(a, "clip", "发送文件", a.MUTED);
        composer.addView(file, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        file.setOnClickListener(v -> a.fileActionsUi.pickFile());
        IconButton emoji = new IconButton(a, "smile", "表情", a.MUTED);
        composer.addView(emoji, new LinearLayout.LayoutParams(a.dp(48), a.dp(48)));
        emoji.setOnClickListener(v -> a.messageActionsUi.showEmoji());

        final String inputPeer = a.selected;
        final int inputGeneration = ++a.editorGeneration;
        a.editor = new ChatInput(a, (uri, mime, release) -> {
            if (a.isDestroyed() || a.isFinishing() || inputGeneration != a.editorGeneration
                    || !a.selected.equals(inputPeer) || a.service == null) {
                return false;
            }
            ChatStore.Conversation target = a.conversation(inputPeer);
            return target != null && a.service.sendKeyboardImage(target.peer, uri, mime, release);
        });
        a.fileActionsUi.configureInput(a.editor);
        a.editor.setContentDescription("消息输入框");
        a.editor.setHint("消息");
        a.editor.setTextSize(a.messageSize());
        a.editor.setTextColor(a.INK);
        a.editor.setHintTextColor(a.MUTED);
        a.editor.setBackground(a.shape(a.PALE, MainActivity.CONTROL_RADIUS));
        a.editor.setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(12));
        a.editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        a.editor.setMaxLines(3);
        a.editor.setMinHeight(a.dp(48));
        a.editor.setFilters(new InputFilter[]{
            (source, start, end, dest, dstart, dend) -> {
                String value = source.subSequence(start, end).toString();
                if (value.equals(MessageText.normalizeLineBreaks(value))) return null;
                // 保留输入法和剪贴板的 Span；仅改换行字符，再交给 LengthFilter 保护长度和代理对。
                SpannableStringBuilder normalized = new SpannableStringBuilder(source, start, end);
                for (int i = normalized.length() - 1; i >= 0; i--) {
                    char ch = normalized.charAt(i);
                    if (ch == '\r' && i + 1 < normalized.length() && normalized.charAt(i + 1) == '\n') {
                        normalized.delete(i, i + 1);
                    } else if (ch == '\r' || ch == 0x000b || ch == 0x2028 || ch == 0x2029) {
                        normalized.replace(i, i + 1, "\n");
                    }
                }
                return normalized;
            },
            new InputFilter.LengthFilter(MessageText.INPUT_LIMIT)
        });
        String rawDraft = a.drafts.read(a.selected);
        String normalizedDraft = MessageText.normalizeLineBreaks(rawDraft);
        if (!normalizedDraft.equals(rawDraft)) a.drafts.save(a.selected, normalizedDraft);
        a.editorSavedText = normalizedDraft;
        a.editor.setText(a.editorSavedText);
        composer.addView(a.editor, a.weight());
        a.editor.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) { }

            public void onTextChanged(CharSequence s, int start, int before, int count) {
                a.saveDraft();
                a.messageActionsUi.updateSendFeedback();
            }

            public void afterTextChanged(Editable value) { }
        });

        a.sendButton = new IconButton(a, "send", "发送消息", Color.WHITE);
        a.sendButton.setBackground(a.shape(a.BLUE, 28));
        LinearLayout.LayoutParams sendParams = new LinearLayout.LayoutParams(a.dp(48), a.dp(48));
        sendParams.leftMargin = a.dp(8);
        composer.addView(a.sendButton, sendParams);
        a.sendButton.setOnClickListener(v -> a.messageActionsUi.send());
        a.messageActionsUi.updateSendFeedback();
    }

    void handleActivityResult(int request, int result, Intent data) {
        if (a.historyStorageUi.result(request, result, data)) return;
        if (request == 49) {
            if (result == MainActivity.RESULT_OK && data != null && a.service != null) {
                a.service.pairCode(data.getStringExtra(QrScanActivity.EXTRA_TEXT));
            }
            return;
        }
        if (request == 25 && (result != MainActivity.RESULT_OK || data == null || data.getData() == null)) {
            a.avatarImageRequest = null;
            return;
        }
        if (result != MainActivity.RESULT_OK || data == null) return;
        if (request != 20 && request != 27 && data.getData() == null) return;
        if (request == 28) {
            try {
                Uri tree = data.getData();
                if (!DocumentsContract.isTreeUri(tree)) throw new IllegalArgumentException("请选择系统授权的文件夹");
                a.getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                if (!a.guestFiles.contains(tree)) a.guestFiles.add(tree);
                a.guestSharingUi.showGuest();
            } catch (RuntimeException e) {
                a.error("文件夹授权失败：" + e.getMessage());
            }
            return;
        }
        if (request == 27) {
            try {
                List<Uri> chosen = MainActivity.selectedFiles(data);
                for (Uri uri : chosen) {
                    a.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                }
                a.guestFiles.clear();
                a.guestFiles.addAll(chosen);
                a.guestSharingUi.showGuest();
            } catch (RuntimeException e) {
                a.error("文件授权失败：" + e.getMessage());
            }
            return;
        }
        if (request == 25) {
            handleAvatarResult(data.getData());
            return;
        }
        if (request == 24) {
            ChatService expected = a.service;
            if (expected == null) {
                a.error("连接服务未就绪，请重新选择");
                return;
            }
            try {
                new SharedFolderSettings(a).acquire(data.getData(), data.getFlags());
            } catch (IOException e) {
                a.error(e.getMessage());
                return;
            }
            expected.shareFolder(data.getData(), success -> {
                if (success && !a.isFinishing() && !a.isDestroyed() && a.service == expected) {
                    a.guestSharingUi.sharing();
                }
            });
            return;
        }
        if (request == 26) {
            ChatStore.Conversation peer = a.conversation(a.pickerPeer);
            if (a.service == null || peer == null) {
                a.error("联系人已失效");
                return;
            }
            try {
                Uri tree = data.getData();
                List<UriPermission> permissions = a.getContentResolver().getPersistedUriPermissions();
                boolean held = permissions.stream()
                        .anyMatch(permission -> permission.isReadPermission() && permission.getUri().equals(tree));
                if (!held && permissions.size() < 96) {
                    try {
                        a.getContentResolver().takePersistableUriPermission(
                                tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (SecurityException unavailable) {
                        // 临时读取授权仍可走受限暂存副本。
                    }
                }
                a.service.sendFolder(peer.peer, data.getData());
            } catch (RuntimeException e) {
                a.error("目录授权失败：" + e.getMessage());
            }
            return;
        }
        if (request == 23) {
            handleWallpaperResult(data.getData());
            return;
        }
        if (request == 22) {
            Uri tree = data.getData();
            int flags = data.getFlags();
            long requestId = ++a.folderRequest;
            a.readFile(() -> {
                a.receivedStorage.validateTree(tree, flags);
                return tree;
            },
                    () -> requestId == a.folderRequest,
                    resultTree -> {
                        a.receivedStorage.setTree(resultTree);
                        if (a.folderLabel != null) a.folderLabel.setText(a.receivedStorage.folderLabel());
                        if (a.service != null) a.service.receiveSettingsChanged();
                        a.error("保存目录已更新，之后接收的文件会自动保存到此目录");
                    });
            return;
        }
        if (request != 20) return;
        if (a.service == null) {
            a.error("连接服务尚未就绪，请重新选择文件");
            return;
        }
        ChatStore.Conversation peer = a.conversation(a.pickerPeer);
        try {
            List<Uri> files = MainActivity.selectedFiles(data);
            if ((data.getFlags() & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
                for (Uri uri : files) {
                    try {
                        a.getContentResolver().takePersistableUriPermission(
                                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (SecurityException ignored) {
                        // 无持久权限的来源仍使用受限副本。
                    }
                }
            }
            if (peer != null) a.service.sendFiles(peer.peer, files);
            else a.error("联系人已失效，请重新选择");
        } catch (IllegalArgumentException e) {
            a.error(e.getMessage());
        }
    }

    private void handleAvatarResult(Uri uri) {
        AvatarSelection expected = a.avatarImageRequest;
        int revision = a.avatarImageRevision;
        a.avatarImageRequest = null;
        if (expected == null || a.avatarSelection != expected || expected.revision != revision
                || !expected.dialog.isShowing()) {
            return;
        }
        String identity = "device:" + a.getSharedPreferences("settings", MainActivity.MODE_PRIVATE)
                .getString("device_id", "");
        expected.loading = true;
        a.appearanceUi.updateAvatarPicker(expected, identity);
        a.avatarLoader.execute(() -> {
            // 窗口实例和选择版本都要匹配；较慢的本地图不能覆盖后来选择的默认/内置头像。
            try {
                String value = UserAvatar.read(a, uri);
                a.runOnUiThread(() -> {
                    if (currentAvatarRequest(expected, revision)) {
                        expected.loading = false;
                        expected.value = value;
                        a.appearanceUi.updateAvatarPicker(expected, identity);
                    }
                });
            } catch (Exception e) {
                a.runOnUiThread(() -> {
                    if (currentAvatarRequest(expected, revision)) {
                        expected.loading = false;
                        a.appearanceUi.updateAvatarPicker(expected, identity);
                        a.error("头像未更改：" + e.getMessage());
                    }
                });
            }
        });
    }

    private void handleWallpaperResult(Uri uri) {
        long requestId = ++a.wallpaperRequest;
        RadioGroup owner = a.wallpaperChoices;
        a.readFile(() -> {
            try (ParcelFileDescriptor fd = a.getContentResolver().openFileDescriptor(uri, "r")) {
                if (fd != null && fd.getStatSize() > 20 * 1024 * 1024) {
                    throw new IOException("请选择不超过 20 MiB 的图片");
                }
            }
            Bitmap validated = ChatWallpaper.load(a, uri);
            validated.recycle();
            a.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            return uri;
        }, () -> requestId == a.wallpaperRequest && a.wallpaperChoices == owner, validatedUri -> {
            a.getSharedPreferences("settings", MainActivity.MODE_PRIVATE).edit()
                    .putString("background_image", validatedUri.toString())
                    .putString("chat_background", "image").apply();
            if (a.wallpaperChoices != null && a.wallpaperChoices.getChildCount() > 0) {
                a.wallpaperChoices.check(a.wallpaperChoices.getChildAt(a.wallpaperChoices.getChildCount() - 1).getId());
            }
            a.error("背景图片已保存；请保存外观设置以应用");
        });
    }

    private boolean currentAvatarRequest(AvatarSelection state, int revision) {
        return !a.isDestroyed() && !a.isFinishing() && a.avatarSelection == state
                && state.revision == revision && state.dialog.isShowing();
    }
}
