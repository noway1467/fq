package org.feiqlight.android;

import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.TransferStage;

/** 在 ChatService 的串行 IO 队列里确定每项终态。事务结束后才能清断点、更新接收线程和界面。 */
final class IncomingOfferCompletion {
    static final String CANCELED = "对方已取消发送", REFUSED = "已拒绝";

    static boolean wasStored(String state) {
        return "已保存".equals(state) || "本机文件已删除".equals(state) || (state != null && state.startsWith("已接收")
                && !state.contains(" · 已拒绝 ") && !state.contains(" · 对方已取消发送 "));
    }

    static boolean ended(String state) {
        return ChatService.wasStored(state) || CANCELED.equals(state) || REFUSED.equals(state);
    }

    static boolean blockedReceive(String state) {
        return REFUSED.equals(state) || CANCELED.equals(state) || "已导入记录".equals(state);
    }

    static boolean outgoingTerminal(String state) {
        return "对方已校验保存".equals(state) || "已取消发送".equals(state) || "对方已拒绝".equals(state);
    }

    /** 统一判定内存与数据库的传输状态能否从 prior 迁移到 next，防止缓存淘汰后终态倒退。 */
    static boolean canTransitionTransfer(boolean outgoing, String prior, String next) {
        if (prior == null || prior.equals(next)) return true;
        if ("已导入记录".equals(prior)) return false;
        if (outgoing) return !outgoingTerminal(prior);
        if (CANCELED.equals(prior) || REFUSED.equals(prior)) {
            return "已保存".equals(next) || next.startsWith("已接收") || "本机文件已删除".equals(next);
        }
        if (wasStored(prior)) {
            return wasStored(next) || "排队中".equals(next) || next.startsWith("连接中");
        }
        return true;
    }

    static boolean canDisplayProgress(boolean outgoing, String prior, String next) {
        if (outgoing && TransferStage.replay(next)) {
            return prior == null || "对方已校验保存".equals(prior) || TransferStage.replay(prior);
        }
        return canTransitionTransfer(outgoing, prior, next);
    }

    static ChatService.FileProgress displayProgress(
            boolean outgoing, ChatService.FileProgress snapshot, ChatService.FileProgress live) {
        if (live != null && live.live && !outgoing && snapshot != null && wasStored(snapshot.state)
                && !blockedReceive(live.state)) return live;
        if (live != null && (snapshot == null || canDisplayProgress(outgoing, snapshot.state, live.state))) return live;
        // 核心只在已有校验保存回执时发 replay；该叠加退出后恢复回执结果。
        if (outgoing && snapshot != null && TransferStage.replay(snapshot.state)) {
            return new ChatService.FileProgress(100, "对方已校验保存", null);
        }
        return snapshot;
    }

    /** 合并逐项持久态、入站取消标记与消息级终态，返回入站附件的权威状态。 */
    static String resolveIncomingState(ChatStore.TransferState saved, boolean canceled, String messageState) {
        if (saved != null && (ended(saved.state) || "已导入记录".equals(saved.state))) return saved.state;
        if (canceled) return CANCELED;
        if (CANCELED.equals(messageState) || REFUSED.equals(messageState)) return messageState;
        return saved != null ? saved.state : wasStored(messageState) ? messageState : null;
    }

    static Runnable commit(ChatService service, LanNode.Peer peer, long packet, String state,
                           ChatService.ReceiveRequest exiting, Integer fileId, String cancellationKey) {
        LanNode.Message message = service.store.findMessage(peer.id(), packet, false);
        List<Runnable> writes = new ArrayList<>(), after = new ArrayList<>();
        boolean imported = message != null && "已导入记录".equals(message.state);
        if (imported && cancellationKey == null) return null;
        if (message != null && !imported && !message.files.isEmpty()) {
            Map<String, ChatStore.TransferState> states = service.store.resolveMessageTransfers(
                    peer.id(), Collections.singletonList(message));
            int saved = 0, deleted = 0, refused = 0, canceled = 0;
            boolean active = false, restored = false, newlyEnded = false;
            for (Protocol.Attachment file : message.files) {
                String key = ChatService.fileKey(peer.id(), packet, file.id, false);
                File target = service.receivedFile(peer, packet, file);
                ChatStore.TransferState previous = states.get(key);
                String prior = previous == null ? null : previous.state;
                boolean derived = previous != null && previous.derived;
                boolean selected = fileId == null || file.id == fileId;
                boolean receiving = service.activeReceives.containsKey(key) || exiting != null && exiting.file.id == file.id;
                active |= receiving;
                String next = prior;
                if (service.storage.exists(target)) {
                    next = "已保存";
                    if (selected) after.add(() -> service.rememberReceivedBefore(key, false));
                } else if (service.receivedBefore.contains(key)) {
                    next = "本机文件已删除";
                    restored |= selected && !ChatService.wasStored(prior);
                } else if ((!ended(prior) || derived && wasStored(prior)) && wasStored(message.state)) {
                    next = "本机文件已删除";
                } else if (selected && !ended(prior)) {
                    next = state;
                    newlyEnded = true;
                }
                if ("本机文件已删除".equals(next)) deleted++;
                else if (ChatService.wasStored(next)) saved++;
                else if (REFUSED.equals(next)) refused++;
                else if (CANCELED.equals(next)) canceled++;
                if (!selected && !derived) continue;
                if (selected && derived && state.equals(next)) newlyEnded = true;
                if (selected && !receiving && (state.equals(next) || service.receivedBefore.contains(key))) {
                    after.add(() -> {
                        try { LanNode.discardPartial(peer, packet, file, target); }
                        catch (IOException error) { service.showError(state + "；断点清理未完成：" + error.getMessage()); }
                        service.rememberReceivedBefore(key, false);
                    });
                }
                if (derived || !next.equals(prior)) {
                    String outcome = next;
                    int percent = "已保存".equals(outcome) ? 100 : 0;
                    writes.add(() -> {
                        if (!service.store.transfer(key, peer.id(), packet, percent, outcome)) {
                            throw new IllegalStateException("附件终态已变更，未提交整批结果");
                        }
                    });
                    after.add(() -> service.main.post(() -> {
                        if (!service.stopped) service.fileProgress(peer.id(), packet, file.id, false, percent, outcome, null);
                    }));
                }
            }
            int total = message.files.size();
            String summary = message.state;
            if (saved + deleted + refused + canceled == total && refused + canceled > 0) {
                if (refused == total || canceled == total) {
                    summary = refused == total ? REFUSED : CANCELED;
                    if (fileId == null && !active && newlyEnded) {
                        message.files.clear();
                        String marker = refused == total ? "[附件已拒绝]" : "[对方已取消发送]";
                        if (!message.text.endsWith(marker)) message.text += (message.text.isEmpty() ? "" : "\n") + marker;
                    }
                } else {
                    summary = "已接收 " + (saved + deleted) + " / " + total
                            + (deleted == 0 ? "" : " · 本机已删除 " + deleted)
                            + (refused == 0 ? "" : " · 已拒绝 " + refused)
                            + (canceled == 0 ? "" : " · 对方已取消发送 " + canceled);
                }
            }
            if (saved + deleted == total && (CANCELED.equals(message.state) || REFUSED.equals(message.state)
                    || message.state.startsWith("已接收 "))) {
                summary = deleted == 0 ? "已保存" : "已接收 " + total + " / " + total + " · 本机已删除 " + deleted;
            }
            if (!summary.equals(message.state) || message.files.isEmpty()) {
                message.state = summary;
                writes.add(() -> service.store.updateIncomingOffer(peer.id(), message));
                after.add(service.store.historyChanged);
            }
            if (restored && !REFUSED.equals(state) && canceled == 0)
                after.add(() -> service.showError("原邀请已失效，请让对方重新发送"));
        }
        SQLiteDatabase db = service.store.getWritableDatabase();
        db.beginTransaction();
        try {
            if (cancellationKey != null) service.store.incomingCancellation(cancellationKey);
            for (Runnable write : writes) write.run();
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        return () -> {
            for (Runnable action : after) action.run();
            if (message != null) service.publish();
        };
    }
}
