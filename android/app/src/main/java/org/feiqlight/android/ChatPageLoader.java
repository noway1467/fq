package org.feiqlight.android;

import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;
import org.feiqlight.android.core.LanNode;

/** 请求和当前页面的状态归 Activity 持有。 */
final class ChatPageLoader {
    private final MainActivity a;

    ChatPageLoader(MainActivity activity) { a = activity; }

    void load() {
        String rawSaved = a.drafts.read(a.selected);
        String saved = MessageText.normalizeLineBreaks(rawSaved);
        if (!saved.equals(rawSaved)) a.drafts.save(a.selected, saved);
        if (a.editor != null && !a.editor.getText().toString().equals(saved)) {
            a.editorSavedText = saved;
            a.editor.setText(saved);
        }
        ChatStore.Conversation item = a.conversation(a.selected);
        a.title.setEllipsize(item != null && item.duplicateName ? TextUtils.TruncateAt.MIDDLE : TextUtils.TruncateAt.END);
        a.title.setText(item == null ? I18n.t("聊天") : item.displayName());
        if (a.chatAvatar != null) {
            a.bindAvatar(a.chatAvatar, a.selected, item == null ? "?" : item.displayName(),
                    item != null && item.peer.online, item == null ? null : item.peer.avatar);
        }
        a.subtitle.setText(I18n.t(item == null ? "正在读取会话…" : (item.peer.online ? "在线" : "离线")));
        if (item != null) a.title.setContentDescription(item.displayName() + " · " + item.peer.id());
        if (a.service == null) return;

        String transferLabel = a.service.transferStatus();
        a.transferStatus.setText(transferLabel.isEmpty() ? ""
                : I18n.dynamic(transferLabel) + " · " + I18n.t(a.service.busy.get() ? "点击取消" : "点击关闭"));
        a.transferStatus.setVisibility(
                transferLabel.isEmpty() || a.service.preparing(a.selected).stream()
                        .anyMatch(batch -> batch.phase == SendPreparationQueue.Phase.ACTIVE)
                        ? View.GONE : View.VISIBLE);
        if (a.chatLoading) {
            a.chatReloadPending = true;
            return;
        }
        String request = a.selected;
        LinearLayout target = a.messages;
        ChatService source = a.service;
        long version = ++a.historyRequestVersion;
        long load = ++a.chatLoadGeneration;
        a.chatLoading = true;
        // 同一联系人也可能已切出再切回；同时校验页面实例和请求版本，不能只比较 ID。
        // 只拒绝已应用结果之前的回调，不因还有更新请求排队而让当前页面一直空白。
        if (a.forceLatest) {
            a.archiveAnchor = null;
            a.pendingMessageLocation = null;
        }
        LanNode.Message anchor = a.archiveAnchor;
        a.returnToLatest.setVisibility(anchor == null ? View.GONE : View.VISIBLE);
        source.chatPage(request, anchor, () -> load == a.chatLoadGeneration && !a.isDestroyed(), found -> {
            a.chatLoading = false;
            if (!a.visible || a.isDestroyed() || a.isFinishing()
                    || a.tasksDialog != null && a.tasksDialog.isShowing()
                    || a.historyDialog != null && a.historyDialog.isShowing()
                    || a.service != source || !a.selected.equals(request)
                    || a.messages != target || anchor != a.archiveAnchor
                    || version < a.historyAppliedVersion) {
                if (a.chatReloadPending) {
                    a.chatReloadPending = false;
                    a.changed();
                }
                return;
            }
            a.historyAppliedVersion = version;
            if (anchor != null && found.rows.isEmpty()) {
                a.archiveAnchor = null;
                a.pendingMessageLocation = null;
                a.error("这条消息已删除");
                a.changed();
                return;
            }
            a.messageListUi.renderChatPage(found);
            if (a.chatReloadPending) {
                a.chatReloadPending = false;
                a.changed();
            }
        }, failure -> {
            a.chatLoading = false;
            a.chatReloadPending = false;
            a.error(failure);
        });
    }
}
