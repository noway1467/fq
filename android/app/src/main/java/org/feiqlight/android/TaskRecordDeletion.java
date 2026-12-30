package org.feiqlight.android;

import android.database.sqlite.SQLiteException;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;

/** 仅移除本机附件记录。接收文件与发送原件始终保留，未结束的发送邀请须先撤销。 */
final class TaskRecordDeletion {
    private record Target(ChatStore.FileTask row, File local, ChatService.FileProgress progress) { }

    private final ChatService service;
    private final long epoch;
    private final List<Target> reserved = new ArrayList<>();
    private final List<Target> deleted = new ArrayList<>();
    private int failed;
    private String failure;

    TaskRecordDeletion(ChatService service) {
        this.service = service;
        epoch = service.receiveEpoch();
    }

    static boolean eligible(ChatStore.FileTask row, String state) {
        return row.message.outgoing ? !TransferTasksUi.taskActive(state) : TransferTasksUi.taskEnded(state);
    }

    static boolean available(ChatService service, ChatStore.FileTask row, String state) {
        if (!eligible(row, state)) return false;
        String key = TaskPageQuery.taskKey(row);
        if (service.replayProgress.containsKey(key)) return false;
        if (row.message.outgoing) return !service.hasActiveOutgoingFile(row.peer, row.message.number, row.file.id);
        File local = row.guestFile != null ? row.guestFile
                : service.receivedFile(row.peer, row.message.number, row.file);
        return !service.activeReceives.containsKey(key) && !service.waiting.containsKey(local.getName())
                && !service.receives.rejecting(row.peer, row.message.number, row.file.id)
                && !service.receivedFileOperations.contains(local);
    }

    void execute(List<ChatStore.FileTask> rows, int count, Consumer<String> done) {
        if (service.receiveCurrent(epoch)) {
            for (ChatStore.FileTask row : rows) reserve(row);
        }
        if (reserved.isEmpty()) {
            finish(count, done);
            return;
        }
        if (!service.queue(() -> {
            try {
                for (Target target : reserved) {
                    if (!service.receiveCurrent(epoch)) break;
                    try {
                        if (remove(target)) deleted.add(target);
                    } catch (IOException | SQLiteException | SecurityException error) {
                        failed++;
                        if (failure == null) failure = error instanceof SQLiteException
                                ? "聊天记录写入失败，请检查存储空间后重试"
                                : TransferFailureFeedback.formatUserMessage(error, null);
                    }
                }
                if (!deleted.isEmpty()) service.publish();
            } finally {
                service.main.post(() -> finish(count, done));
            }
        })) {
            failed = reserved.size();
            failure = "服务忙，请重试";
            finish(count, done);
        }
    }

    private void reserve(ChatStore.FileTask row) {
        String key = TaskPageQuery.taskKey(row);
        ChatService.FileProgress progress = service.fileProgress.get(key);
        String state = TransferTasksUi.taskState(row, TransferTasksUi.taskProgress(row, progress));
        if (!available(service, row, state)) return;
        File local = row.guestFile;
        if (!row.message.outgoing) {
            if (local == null) local = service.receivedFile(row.peer, row.message.number, row.file);
            if (!service.receivedFiles.reserveDeletion(local)) return;
        }
        reserved.add(new Target(row, local, progress));
    }

    private boolean remove(Target target) throws IOException {
        ChatStore.FileTask row = target.row;
        if (row.guestFile != null) return service.receivedFiles.removeGuestRecord(row, epoch);
        LanNode.Message latest = service.store.findMessage(row.peer, row.message.number, row.message.outgoing);
        if (latest == null || latest.time != row.message.time) return false;
        ChatStore.TransferState state = service.store.authoritativeTransfer(
                row.peer, latest.number, row.file.id, latest.outgoing, latest.state);
        String current = state == null ? TransferTasksUi.taskState(row, null) : state.state;
        if (!eligible(row, current)) return false;
        for (Protocol.Attachment file : latest.files) {
            if (file.id != row.file.id) continue;
            if (file.size != row.file.size || !file.name.equals(row.file.name)
                    || !Objects.equals(file.sha256, row.file.sha256)) return false;
            if (!service.receiveCurrent(epoch)) return false;
            if (latest.outgoing) return removeOutgoing(row, latest, current);
            // 主线程占用期间所有接收入口均禁止重新排队，后台只读并发状态。
            if (!service.receivedFileOperations.contains(target.local)
                    || service.activeReceives.containsKey(TaskPageQuery.taskKey(row))
                    || service.receives.rejecting(row.peer, latest.number, file.id)) return false;
            service.store.deleteAttachmentRecord(row.peer, latest.number, false, file.id);
            return true;
        }
        return false;
    }

    private boolean removeOutgoing(ChatStore.FileTask row, LanNode.Message latest, String state) throws IOException {
        LanNode node = service.node;
        boolean pending = !TransferTasksUi.taskEnded(state);
        if (node != null) {
            return node.commitIdleFileDeletion(row.peer, latest.number, row.file.id, latest.state, pending,
                    () -> commitOutgoing(row));
        }
        if (service.connecting) return false;
        if (pending) {
            File root = new File(service.getFilesDir(), "security");
            LanNode.cancelStoredOffer(root, row.peer, latest.number, row.file.id);
        }
        return commitOutgoing(row);
    }

    private boolean commitOutgoing(ChatStore.FileTask row) {
        if (!service.receiveCurrent(epoch)) return false;
        service.store.deleteAttachmentRecord(row.peer, row.message.number, true, row.file.id);
        service.retrying.remove(row.peer + "/" + row.message.number);
        return true;
    }

    private void finish(int count, Consumer<String> done) {
        for (Target target : reserved) {
            if (target.local != null) service.receivedFileOperations.remove(target.local);
        }
        if (service.stopped) return;
        for (Target target : deleted) {
            if (target.row.guestFile != null) continue;
            String key = TaskPageQuery.taskKey(target.row);
            if (!target.row.message.outgoing && service.fileProgress.get(key) != target.progress
                    || service.replayProgress.containsKey(key)
                    || service.activeReceives.containsKey(key)
                    || target.local != null && service.waiting.containsKey(target.local.getName())) continue;
            service.fileProgress.remove(key);
            service.outgoingExists.remove(key);
            if (!target.row.message.outgoing) service.rememberReceivedBefore(key, false);
        }
        service.drainReceives();
        service.changed();
        if (!deleted.isEmpty()) service.notifyTransfers.run();
        int skipped = count - deleted.size() - failed;
        String reason = service.receiveCurrent(epoch) ? " 条，文件或任务状态已变化" : " 条，连接状态已变更";
        done.accept("已删除 " + deleted.size() + " 条记录" + (skipped == 0 ? "" : "，跳过 " + skipped + reason)
                + (failed == 0 ? "" : "，失败 " + failed + " 条 · " + failure));
    }
}
