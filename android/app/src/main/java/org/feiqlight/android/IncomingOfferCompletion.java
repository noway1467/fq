package org.feiqlight.android;

import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.feiqlight.android.core.IncomingBatchState;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.TransferStage;

/** 在 ChatService 的串行 IO 队列里确定每项终态。事务结束后才能清断点、更新接收线程和界面。 */
final class IncomingOfferCompletion {
    static final String CANCELED = IncomingBatchState.CANCELED;
    static final String REFUSED = IncomingBatchState.REFUSED;

    private static final class AttachmentTarget {
        final Protocol.Attachment attachment;
        final File target;

        AttachmentTarget(Protocol.Attachment attachment, File target) {
            this.attachment = attachment;
            this.target = target;
        }
    }

    static boolean wasStored(String state) { return IncomingBatchState.wasStored(state); }

    static boolean ended(String state) { return IncomingBatchState.ended(state); }

    static boolean blockedReceive(String state) { return IncomingBatchState.blockedReceive(state); }

    static boolean outgoingTerminal(String state) { return IncomingBatchState.outgoingTerminal(state); }

    /** 统一判定内存与数据库的传输状态能否从 prior 迁移到 next，防止缓存淘汰后终态倒退。 */
    static boolean canTransitionTransfer(boolean outgoing, String prior, String next) {
        return IncomingBatchState.canTransitionTransfer(outgoing, prior, next);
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
        return IncomingBatchState.resolveIncomingState(saved == null ? null : saved.state, canceled, messageState);
    }

    static final class Committed implements Runnable {
        final IncomingBatchState.BatchOutcome batch;
        private final List<Runnable> after;

        Committed(IncomingBatchState.BatchOutcome batch, List<Runnable> after) {
            this.batch = batch;
            this.after = after;
        }

        @Override public void run() {
            for (Runnable action : after) action.run();
        }
    }

    static Committed commit(ChatService service, LanNode.Peer peer, long packet, String state,
                           ChatService.ReceiveRequest exiting, Integer fileId, String cancellationKey) {
        LanNode.Message message = service.store.findMessage(peer.id(), packet, false);
        List<Runnable> writes = new ArrayList<>(), after = new ArrayList<>();
        boolean imported = message != null && IncomingBatchState.IMPORTED.equals(message.state);
        if (imported && cancellationKey == null) return null;
        IncomingBatchState.BatchOutcome batch = null;
        if (message != null && !imported && !message.files.isEmpty()) {
            Map<String, ChatStore.TransferState> states = service.store.resolveMessageTransfers(
                    peer.id(), Collections.singletonList(message));
            List<IncomingBatchState.ItemInput> inputs = new ArrayList<>(message.files.size());
            Map<Integer, AttachmentTarget> targets = new HashMap<>();
            for (Protocol.Attachment file : message.files) {
                if (targets.containsKey(file.id)) continue;
                String key = ChatService.fileKey(peer.id(), packet, file.id, false);
                File target = service.receivedFile(peer, packet, file);
                ChatStore.TransferState previous = states.get(key);
                boolean receiving = service.activeReceives.containsKey(key)
                        || (exiting != null && exiting.file.id == file.id);
                inputs.add(new IncomingBatchState.ItemInput(
                        file.id,
                        previous == null ? null : previous.state,
                        service.storage.exists(target),
                        service.receivedBefore.contains(key),
                        receiving,
                        previous != null && previous.derived));
                targets.put(file.id, new AttachmentTarget(file, target));
            }
            batch = IncomingBatchState.apply(message.state, state, fileId, inputs);
            for (IncomingBatchState.ItemOutcome item : batch.items) {
                String key = ChatService.fileKey(peer.id(), packet, item.id, false);
                boolean selected = fileId == null || item.id == fileId;
                if (selected && IncomingBatchState.SAVED.equals(item.nextState)) {
                    after.add(() -> service.rememberReceivedBefore(key, false));
                }
                if (item.shouldDiscardPartial) {
                    AttachmentTarget target = targets.get(item.id);
                    after.add(() -> {
                        try { LanNode.discardPartial(peer, packet, target.attachment, target.target); }
                        catch (IOException error) { service.showError(state + "；断点清理未完成：" + error.getMessage()); }
                        service.rememberReceivedBefore(key, false);
                    });
                }
                if (item.shouldWrite) {
                    String outcome = item.nextState;
                    int percent = IncomingBatchState.SAVED.equals(outcome) ? 100 : 0;
                    writes.add(() -> {
                        if (!service.store.transfer(key, peer.id(), packet, percent, outcome)) {
                            throw new IllegalStateException("附件终态已变更，未提交整批结果");
                        }
                    });
                    after.add(() -> service.main.post(() -> {
                        if (!service.stopped) {
                            service.transfers.restoreProgress(new ChatStore.TransferState(key, percent, outcome));
                        }
                    }));
                }
            }
            if (batch.clearFiles) {
                message.files.clear();
                if (!message.text.endsWith(batch.clearMarker)) {
                    message.text += (message.text.isEmpty() ? "" : "\n") + batch.clearMarker;
                }
            }
            if (!batch.summaryState.equals(message.state) || message.files.isEmpty()) {
                message.state = batch.summaryState;
                writes.add(() -> service.store.updateIncomingOffer(peer.id(), message));
                after.add(service.store.historyChanged);
            }
            if (batch.expiredNotice) {
                after.add(() -> service.showError("原邀请已失效，请让对方重新发送"));
            }
        }
        SQLiteDatabase db = service.store.getWritableDatabase();
        db.beginTransaction();
        try {
            if (cancellationKey != null) service.store.incomingCancellation(cancellationKey);
            for (Runnable write : writes) write.run();
            if (REFUSED.equals(state) && batch != null) {
                RejectionOutbox.record(db, peer, packet, fileId, batch, service.activeReceives.keySet());
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        if (message != null) after.add(service::publish);
        return new Committed(batch, after);
    }
}
