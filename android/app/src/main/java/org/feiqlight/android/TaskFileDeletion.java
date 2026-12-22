package org.feiqlight.android;

import android.database.sqlite.SQLiteException;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.feiqlight.android.core.IncomingBatchState;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.TransferStage;

/** 删除粒度是选中的接收附件。确认前记录文件版本，确认后沿用逐件占用、提交和失败回滚。 */
final class TaskFileDeletion {
    private final ChatService service;
    private final long epoch;
    private final Map<File, ChatStore.FileTask> targets = new LinkedHashMap<>();
    private final Map<File, String> versions = new LinkedHashMap<>();
    private record Reservation(File target, ChatService.ReceiveRequest waiting, ChatService.FileProgress progress) { }
    private String reviewFailure;
    private String failure;
    private int deleted;
    private int failed;

    TaskFileDeletion(ChatService service) {
        this.service = service;
        epoch = service.receiveEpoch();
    }

    void review(List<ChatStore.FileTask> rows, Runnable done) {
        for (ChatStore.FileTask row : rows) {
            File target = candidate(service, row);
            if (target != null) targets.put(target, row);
        }
        if (targets.isEmpty() || !service.queue(() -> {
            try {
                for (File target : targets.keySet()) {
                    if (!service.receiveCurrent(epoch)) break;
                    try {
                        String version = service.storage.cleanupVersion(target);
                        if (version != null) versions.put(target, version);
                    } catch (IOException | SecurityException unavailable) {
                        if (reviewFailure == null) {
                            reviewFailure = TransferFailureFeedback.formatUserMessage(unavailable, null);
                        }
                    }
                }
            } finally {
                service.main.post(done);
            }
        })) done.run();
    }

    static File candidate(ChatService service, ChatStore.FileTask row) {
        if (row.message.outgoing || row.unavailable) return null;
        File target = row.guestFile;
        if (target == null) {
            if (service.activeReceives.containsKey(TaskPageQuery.taskKey(row))) return null;
            ChatService.FileProgress live = service.progress(row.peer, row.message.number, row.file.id, false);
            String state = TransferTasksUi.taskState(row, TransferTasksUi.taskProgress(row, live));
            if (!IncomingBatchState.SAVED.equals(state)) return null;
            target = service.receivedFile(row.peer, row.message.number, row.file);
        } else if (!row.stored) return null;
        return service.receivedFileOperations.contains(target) ? null : target;
    }

    int count() { return versions.size(); }

    String emptyReason() {
        return reviewFailure != null ? reviewFailure : "所选任务中没有可删除的接收文件，请检查保存位置或稍后重试";
    }

    String detail(int selected) {
        boolean guest = versions.keySet().stream().anyMatch(file -> targets.get(file).guestFile != null);
        return "已选 " + selected + " 项，将删除 " + count() + " 个已保存的接收文件。"
                + (selected > count() ? "其余 " + (selected - count()) + " 项将跳过。" : "")
                + (reviewFailure == null ? "" : "\n" + reviewFailure)
                + "\n聊天记录与发送原件保留。" + (guest ? "访客文件无法重新接收。" : "") + "此操作无法撤销。";
    }

    void execute(Consumer<String> done) {
        if (!service.receiveCurrent(epoch)) {
            done.accept("连接状态已变更，请重新选择文件");
            return;
        }
        List<Reservation> reserved = new ArrayList<>();
        for (File target : versions.keySet()) {
            ChatStore.FileTask row = targets.get(target);
            if (!target.equals(candidate(service, row)) || !service.receivedFiles.reserveDeletion(target)) continue;
            reserved.add(new Reservation(target, service.waiting.get(target.getName()),
                    service.fileProgress.get(TaskPageQuery.taskKey(row))));
        }
        if (reserved.isEmpty() || !service.queue(() -> {
            try {
                LanNode.Transfer token = new LanNode.Transfer();
                for (Reservation item : reserved) {
                    if (!service.receiveCurrent(epoch)) break;
                    try {
                        if (delete(item.target, token)) {
                            deleted++;
                            service.main.post(() -> publish(item));
                        }
                    } catch (IOException | SQLiteException | SecurityException error) {
                        failed++;
                        if (failure == null) failure = error instanceof SQLiteException
                                ? "聊天记录写入失败，请检查存储空间后重试"
                                : TransferFailureFeedback.formatUserMessage(error, null);
                    }
                }
            } finally {
                service.main.post(() -> finish(reserved, done));
            }
        })) finish(reserved, done);
    }

    private boolean delete(File target, LanNode.Transfer token) throws IOException {
        ChatStore.FileTask row = targets.get(target);
        String version = versions.get(target);
        if (row.guestFile != null) {
            return service.getSharedPreferences("guest_received", ChatService.MODE_PRIVATE).contains(target.getName())
                    && service.storage.deleteReviewed(target, version, token);
        }
        LanNode.Message message = service.store.findMessage(row.peer, row.message.number, false);
        if (message == null || message.files.stream().noneMatch(file -> file.id == row.file.id
                && file.size == row.file.size && file.name.equals(row.file.name))) return false;
        ChatStore.TransferState current = service.store.authoritativeTransfer(
                row.peer, row.message.number, row.file.id, false, message.state);
        if (current != null && (TransferStage.active(current.state) || IncomingBatchState.DELETED.equals(current.state)
                || IncomingBatchState.IMPORTED.equals(current.state))) return false;
        return service.receivedFiles.commitDeletion(TaskPageQuery.taskKey(row), row.peer, row.message.number, target,
                true, epoch, version, token);
    }

    private void publish(Reservation item) {
        if (service.stopped) return;
        ChatStore.FileTask row = targets.get(item.target);
        if (row.guestFile != null) {
            service.changed();
            return;
        }
        // 本机删除已提交，切换连接只中止余项。新接收可能复用同一个附件键。
        String key = TaskPageQuery.taskKey(row);
        String name = item.target.getName();
        ChatService.ReceiveRequest current = service.waiting.get(name);
        if (current != null && current != item.waiting || service.activeReceives.containsKey(key)
                || service.fileProgress.get(key) != item.progress) return;
        service.waiting.remove(name);
        service.transfers.restoreProgress(new ChatStore.TransferState(key, 0, IncomingBatchState.DELETED));
    }

    private void finish(List<Reservation> reserved, Consumer<String> done) {
        try {
            if (service.stopped) return;
            if (deleted > 0) {
                service.changed();
                service.notifyTransfers.run();
            }
            int skipped = count() - deleted - failed;
            String reason = service.receiveCurrent(epoch) ? " 个处理中或已变更的文件" : " 个，连接状态已变更";
            done.accept("已删除 " + deleted + " 个接收文件"
                    + (skipped == 0 ? "" : "，跳过 " + skipped + reason)
                    + (failed == 0 ? "" : "，失败 " + failed + " 个")
                    + (failure == null ? "" : " · " + failure));
        } finally {
            for (Reservation item : reserved) service.receivedFileOperations.remove(item.target);
            service.drainReceives();
        }
    }
}
