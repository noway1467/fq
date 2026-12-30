package org.feiqlight.android;

import android.app.Dialog;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.feiqlight.android.core.ReceiveRetry;

/** 传输任务列表按当前筛选范围执行批量暂停、继续、只重试失败与取消未完成任务。 */
final class TransferBatchActions {
    private final MainActivity a;
    private final TransferTasksUi ui;
    private boolean busy;

    TransferBatchActions(MainActivity activity, TransferTasksUi ui) {
        this.a = activity;
        this.ui = ui;
    }

    boolean isBusy() {
        return busy;
    }

    void reset() {
        busy = false;
    }

    static boolean isFailedRetryableIncoming(
            ChatStore.FileTask item, String state, ChatService.FileProgress progress) {
        if (item == null || item.guestFile != null || item.message.outgoing) return false;
        if (TransferTasksUi.taskEnded(state) || TransferTasksUi.taskComplete(state)
                || TransferTasksUi.taskActive(state)) {
            return false;
        }
        if ("已暂停".equals(state) || "已拒绝".equals(state) || "对方已取消发送".equals(state)
                || "本机文件已删除".equals(state) || "排队中".equals(state)
                || state.startsWith("待接收")) {
            return false;
        }
        // 主动取消同样提供单项重试，但不属于本次批量恢复的失败项。
        if (progress != null) return progress.retryPolicy == ReceiveRetry.INTERRUPTED;
        if (item.savedProgress != null) return item.retryPolicy() == ReceiveRetry.INTERRUPTED;
        return ReceiveRetry.legacy(state) == ReceiveRetry.INTERRUPTED;
    }

    static boolean isFailedRetryableOutgoing(ChatStore.FileTask item, String state) {
        if (item == null || item.guestFile != null || !item.message.outgoing) return false;
        if ("对方已暂停".equals(state)) return false;
        if (TransferTasksUi.taskEnded(state) || TransferTasksUi.taskComplete(state)
                || TransferTasksUi.taskActive(state)) {
            return false;
        }
        // 附件流中断或保存回执未到时，原邀请本身仍可能已经送达。
        return item.message.canRetry();
    }

    static boolean isCancelableIncoming(ChatStore.FileTask item, String state) {
        if (item == null || item.guestFile != null || item.message.outgoing) return false;
        if (TransferTasksUi.taskEnded(state) || TransferTasksUi.taskComplete(state)) return false;
        return !"已保存".equals(state)
                && !"已拒绝".equals(state)
                && !"对方已取消发送".equals(state)
                && !"本机文件已删除".equals(state);
    }

    private boolean canCancelOutgoing(ChatStore.FileTask item, String state) {
        return item.guestFile == null && item.message.outgoing && !TransferTasksUi.taskEnded(state)
                && a.service.canCancelOutgoingFile(item.peer, item.message.number, item.file.id);
    }

    void fillQueueMenu(LinearLayout options, Dialog menu, List<ChatStore.FileTask> rows, int failed, boolean loading) {
        ChatService source = a.service;
        boolean resume = false, pause = false, cancel = false;
        for (ChatStore.FileTask item : rows) {
            String state = ui.taskState(item);
            if (!resume) resume = ui.resumeContact(item, state) != null;
            if (!pause) pause = canPauseReceive(item, state);
            if (!cancel) cancel = isCancelableIncoming(item, state) || canCancelOutgoing(item, state);
            if (resume && pause && cancel) break;
        }
        options.removeAllViews();
        TextView subtitle = a.text(I18n.t("作用于当前筛选范围"), 12, a.MUTED);
        subtitle.setPaddingRelative(a.dp(12), 0, a.dp(12), a.dp(6));
        options.addView(subtitle);
        if (resume) a.fileActionsUi.fileAction(options, menu, "继续全部接收", ui::continueCurrentReceives);
        if (pause) a.fileActionsUi.fileAction(options, menu, "暂停全部接收", this::pauseCurrentScope);
        if (failed > 0) a.fileActionsUi.fileAction(options, menu, "管理失败项",
                I18n.tf("管理失败项 ({0})", failed), ui::showFailedRetrySheet);
        if (cancel) a.fileActionsUi.fileAction(options, menu, "取消未完成任务", () -> cancelCurrentScope(true));
        int queued = source.queuedTransfers();
        if (queued > 0) {
            a.fileActionsUi.fileAction(options, menu, "取消排队发送任务", () -> a.fileActionsUi.confirm(
                    "取消排队发送任务？",
                    I18n.tf("取消尚未开始的 {0} 项发送任务？正在传输和已保存的文件不受影响。", queued),
                    "取消排队", () -> {
                        if (a.service == source) source.cancelQueuedTransfers();
                    }));
        }
        if (options.getChildCount() == 1) {
            TextView empty = a.text(I18n.t(loading ? "正在读取…" : "当前筛选范围内没有可批量处理的任务"), 14, a.MUTED);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, a.dp(16), 0, a.dp(16));
            options.addView(empty);
        }
    }

    void pauseCurrentScope() {
        ChatService source = a.service;
        if (busy || source == null || a.taskAdapter == null) return;
        busy = true;
        ui.currentScopeTasks(rows -> {
            try {
                if (a.service != source) return;
                pauseReceives(rows);
            } finally {
                busy = false;
                if (a.taskAdapter != null) a.taskAdapter.requestImmediateRefresh();
            }
        }, () -> busy = false);
    }

    int pauseReceives(List<ChatStore.FileTask> rows) {
        ChatService source = a.service;
        List<ChatStore.FileTask> pausable = new ArrayList<>();
        for (ChatStore.FileTask item : rows) {
            if (canPauseReceive(item, ui.taskState(item))) pausable.add(item);
        }
        if (!pausable.isEmpty()) source.pauseReceives(pausable);
        return pausable.size();
    }

    boolean canPauseReceive(ChatStore.FileTask item, String state) {
        ChatService source = a.service;
        if (source == null || item.guestFile != null || item.message.outgoing
                || TransferTasksUi.taskEnded(state)) return false;
        ChatService.FileProgress progress = ui.taskProgress(item);
        return "排队中".equals(state) || progress != null && progress.task != null
                || source.activeReceives.containsKey(TaskPageQuery.taskKey(item));
    }

    static final class FailedEntry {
        final String id;
        final boolean outgoing;
        final ChatStore.FileTask primary;
        final String primaryFileName;
        final String displayTitle;
        final String peerName;
        final String metaText;
        final String failureReason;
        final int fileCount;

        FailedEntry(String id, boolean outgoing, ChatStore.FileTask primary, String primaryFileName,
                String displayTitle, String peerName, String metaText, String failureReason, int fileCount) {
            this.id = id;
            this.outgoing = outgoing;
            this.primary = primary;
            this.primaryFileName = primaryFileName;
            this.displayTitle = displayTitle;
            this.peerName = peerName;
            this.metaText = metaText;
            this.failureReason = failureReason;
            this.fileCount = fileCount;
        }
    }

    static String failedKey(ChatStore.FileTask item, ChatService.FileProgress progress) {
        String state = TransferTasksUi.taskState(item, progress);
        if (isFailedRetryableIncoming(item, state, progress)) return "in:" + TaskPageQuery.taskKey(item);
        if (isFailedRetryableOutgoing(item, state)) return "out:" + item.peer + "/" + item.message.number;
        return null;
    }

    List<FailedEntry> collectFailedEntries(List<ChatStore.FileTask> rows, long now) {
        List<FailedEntry> result = new ArrayList<>();
        if (rows == null || rows.isEmpty()) return result;
        Map<String, List<ChatStore.FileTask>> outgoingGroups = new HashMap<>();
        List<String> order = new ArrayList<>();
        Map<String, ChatStore.FileTask> incomingByKey = new HashMap<>();
        for (ChatStore.FileTask item : rows) {
            String key = failedKey(item, ui.taskProgress(item));
            if (key == null) continue;
            if (!item.message.outgoing) {
                if (!incomingByKey.containsKey(key)) {
                    incomingByKey.put(key, item);
                    order.add(key);
                }
            } else {
                List<ChatStore.FileTask> group = outgoingGroups.get(key);
                if (group == null) {
                    group = new ArrayList<>();
                    outgoingGroups.put(key, group);
                    order.add(key);
                }
                group.add(item);
            }
        }
        for (String key : order) {
            if (key.startsWith("in:")) {
                ChatStore.FileTask item = incomingByKey.get(key);
                String state = ui.taskState(item);
                ChatService.FileProgress progress = ui.taskProgress(item);
                ChatStore.Conversation contact = a.conversation(item.peer);
                String peerName = contact == null ? I18n.t("已移除的设备") : contact.displayName();
                String time = TransferTasksUi.taskTime(item.message.time, now);
                String meta = I18n.tf("来自 {0}", peerName) + " · " + MainActivity.size(item.file.size)
                        + (time.isEmpty() ? "" : " · " + time);
                String reason = ui.taskLabel(item, state, progress);
                result.add(new FailedEntry(key, false, item, item.file.name, item.file.name,
                        peerName, meta, reason, 1));
            } else {
                List<ChatStore.FileTask> group = outgoingGroups.get(key);
                ChatStore.FileTask first = group.get(0);
                int count = group.size();
                long totalSize = 0;
                for (ChatStore.FileTask f : group) totalSize += f.file.size;
                ChatStore.Conversation contact = a.conversation(first.peer);
                String peerName = contact == null ? I18n.t("已移除的设备") : contact.displayName();
                String time = TransferTasksUi.taskTime(first.message.time, now);
                String title = count == 1 ? first.file.name
                        : I18n.tf("{0} 等 {1} 个文件", first.file.name, count);
                String meta = I18n.tf("发送给 {0}", peerName) + " · " + MainActivity.size(totalSize)
                        + (time.isEmpty() ? "" : " · " + time);
                String recordState = first.message.state == null ? "" : first.message.state;
                String fileState = ui.taskState(first);
                String rawReason = !recordState.isEmpty() ? recordState : fileState;
                if (rawReason == null || rawReason.isEmpty()) rawReason = "发送失败";
                result.add(new FailedEntry(key, true, first, first.file.name, title,
                        peerName, meta, I18n.dynamic(rawReason), count));
            }
        }
        return result;
    }

    boolean retryEntry(FailedEntry entry) {
        ChatService source = a.service;
        if (busy || source == null || entry == null) return false;
        if (!entry.id.equals(failedKey(entry.primary, ui.taskProgress(entry.primary)))) return false;
        ChatStore.Conversation contact = a.conversation(entry.primary.peer);
        if (contact == null) {
            a.error("联系人已移除，请重新添加后操作");
            return false;
        }
        if (!entry.outgoing) {
            source.receive(contact.peer, entry.primary.message.number, entry.primary.file);
        } else {
            source.retryMessage(contact.peer, entry.primary.message, ignored -> {
                if (a.taskAdapter != null) a.taskAdapter.requestImmediateRefresh();
            });
        }
        if (a.taskAdapter != null) a.taskAdapter.requestImmediateRefresh();
        return true;
    }

    void dismissEntry(FailedEntry entry, Runnable done) {
        ChatService source = a.service;
        if (busy || source == null || entry == null) {
            if (done != null) done.run();
            return;
        }
        if (!entry.outgoing) {
            ChatStore.FileTask item = entry.primary;
            if (!entry.id.equals(failedKey(item, ui.taskProgress(item))) || canPauseReceive(item, ui.taskState(item))) {
                if (done != null) done.run();
                return;
            }
            source.receives.cancelInactive(item.peer, item.message.number, item.file.id, false, done);
            return;
        }
        source.transfers.stopOutgoingRetry(entry.primary.peer, entry.primary.message, stopped -> {
            if (a.taskAdapter != null) a.taskAdapter.requestImmediateRefresh();
            if (done != null) done.run();
        });
    }

    void retryFailedCurrentScope() {
        ChatService source = a.service;
        if (busy || source == null || a.taskAdapter == null) return;
        busy = true;
        ui.currentScopeTasks(rows -> {
            try {
                if (a.service != source) return;
                int count = 0;
                Set<String> retriedOutgoing = new HashSet<>();
                for (ChatStore.FileTask item : rows) {
                    String state = ui.taskState(item);
                    ChatService.FileProgress progress = ui.taskProgress(item);
                    ChatStore.Conversation contact = a.conversation(item.peer);
                    if (contact == null) continue;
                    if (isFailedRetryableIncoming(item, state, progress)) {
                        source.receive(contact.peer, item.message.number, item.file);
                        count++;
                    } else if (isFailedRetryableOutgoing(item, state)) {
                        String packetKey = item.peer + "/" + item.message.number;
                        if (retriedOutgoing.add(packetKey)) {
                            source.retryMessage(contact.peer, item.message, ignored -> {});
                            count++;
                        }
                    }
                }
                if (count == 0) a.error("当前范围内没有可重试的失败项");
            } finally {
                busy = false;
                if (a.taskAdapter != null) a.taskAdapter.requestImmediateRefresh();
            }
        }, () -> busy = false);
    }

    void cancelCurrentScope(boolean requireConfirm) {
        ChatService source = a.service;
        TaskAdapter adapter = a.taskAdapter;
        if (busy || source == null || adapter == null) return;
        busy = true;
        ui.currentScopeTasks(rows -> {
            if (a.service != source) {
                busy = false;
                return;
            }
            List<ChatStore.FileTask> incomingTargets = new ArrayList<>();
            List<ChatStore.FileTask> outgoingTargets = new ArrayList<>();
            for (ChatStore.FileTask item : rows) {
                String state = ui.taskState(item);
                if (isCancelableIncoming(item, state)) {
                    incomingTargets.add(item);
                } else if (canCancelOutgoing(item, state)) {
                    outgoingTargets.add(item);
                }
            }
            int total = incomingTargets.size() + outgoingTargets.size();
            if (total == 0) {
                busy = false;
                a.error("当前范围内没有可取消的未完成任务");
                return;
            }
            Runnable execute = () -> {
                try {
                    if (a.service != source) return;
                    for (ChatStore.FileTask item : incomingTargets) {
                        source.cancelFile(item.peer, item.message.number, item.file.id);
                    }
                    for (ChatStore.FileTask item : outgoingTargets) {
                        source.transfers.cancelOutgoingFile(
                                item.peer, item.message, item.file.id, ignored -> {});
                    }
                } finally {
                    busy = false;
                    if (a.taskAdapter != null) a.taskAdapter.requestImmediateRefresh();
                }
            };
            if (!requireConfirm) {
                execute.run();
                return;
            }
            busy = false;
            long generation = adapter.selectionGeneration;
            long selection = adapter.selected.generation();
            String detail = I18n.tf("将取消当前筛选范围内 {0} 项未完成任务（接收 {1} 项、已发邀请 {2} 项）。\n已保存、已拒绝及其他会话的任务不受影响，本机原文件保留。",
                    total, incomingTargets.size(), outgoingTargets.size());
            a.fileActionsUi.confirm("取消当前范围未完成任务？", detail, "取消任务", () -> {
                if (busy || a.service != source || a.taskAdapter != adapter || !adapter.dialog.isShowing()
                        || adapter.selectionGeneration != generation || adapter.selected.generation() != selection) return;
                busy = true;
                execute.run();
            });
        }, () -> busy = false);
    }
}
