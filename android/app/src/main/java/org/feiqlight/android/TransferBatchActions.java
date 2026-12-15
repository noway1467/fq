package org.feiqlight.android;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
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
        if (progress != null && progress.retryPolicy == ReceiveRetry.INTERRUPTED) return true;
        return item.retryPolicy() == ReceiveRetry.INTERRUPTED
                || state.contains("失败")
                || state.contains("断开")
                || state.contains("中断")
                || state.contains("重试")
                || state.contains("续传");
    }

    static boolean isFailedRetryableOutgoing(ChatStore.FileTask item, String state) {
        if (item == null || item.guestFile != null || !item.message.outgoing) return false;
        if (TransferTasksUi.taskEnded(state) || TransferTasksUi.taskComplete(state)
                || TransferTasksUi.taskActive(state)) {
            return false;
        }
        if ("对方已校验保存".equals(state) || "对方已拒绝".equals(state) || "已取消发送".equals(state)) {
            return false;
        }
        return item.message.canRetry()
                || state.contains("失败")
                || state.contains("未确认")
                || state.contains("中断");
    }

    static boolean isCancelableIncoming(ChatStore.FileTask item, String state) {
        if (item == null || item.guestFile != null || item.message.outgoing) return false;
        if (TransferTasksUi.taskEnded(state) || TransferTasksUi.taskComplete(state)) return false;
        return !"已保存".equals(state)
                && !"已拒绝".equals(state)
                && !"对方已取消发送".equals(state)
                && !"本机文件已删除".equals(state);
    }

    void pauseCurrentScope() {
        ChatService source = a.service;
        if (busy || source == null || a.taskAdapter == null) return;
        busy = true;
        ui.currentScopeTasks(rows -> {
            try {
                if (a.service != source) return;
                List<ChatStore.FileTask> pausable = new ArrayList<>();
                for (ChatStore.FileTask item : rows) {
                    if (item.guestFile != null || item.message.outgoing) continue;
                    String state = ui.taskState(item);
                    if (TransferTasksUi.taskEnded(state) || TransferTasksUi.taskComplete(state)) continue;
                    ChatService.FileProgress p = ui.taskProgress(item);
                    boolean activeOrQueued = "排队中".equals(state)
                            || (p != null && p.task != null)
                            || source.activeReceives.containsKey(
                                    ChatService.fileKey(item.peer, item.message.number, item.file.id, false));
                    if (activeOrQueued) pausable.add(item);
                }
                if (!pausable.isEmpty()) source.pauseReceives(pausable);
            } finally {
                busy = false;
                if (a.taskAdapter != null) a.taskAdapter.requestImmediateRefresh();
            }
        }, () -> busy = false);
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
        TaskPageQuery scope = adapter.selection();
        String scopePeer = scope.source.startsWith("peer:") ? scope.source.substring(5) : "";
        boolean includePreparations = !"guest".equals(scope.source);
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
                } else if (item.guestFile == null
                        && item.message.outgoing
                        && !TransferTasksUi.taskEnded(state)
                        && !TransferTasksUi.taskComplete(state)
                        && source.canCancelOutgoingFile(item.peer, item.message.number, item.file.id)) {
                    outgoingTargets.add(item);
                }
            }
            List<SendPreparationQueue.Preparation> prepTargets = new ArrayList<>();
            if (includePreparations) {
                for (SendPreparationQueue.Preparation prep : source.preparations.preparing) {
                    if (prep.canceled) continue;
                    if (!scopePeer.isEmpty() && !scopePeer.equals(prep.peer)) continue;
                    prepTargets.add(prep);
                }
            }
            int total = incomingTargets.size() + outgoingTargets.size() + prepTargets.size();
            if (total == 0) {
                busy = false;
                a.error("当前范围内没有可取消的未完成任务");
                return;
            }
            Runnable execute = () -> {
                try {
                    if (a.service != source) return;
                    for (SendPreparationQueue.Preparation prep : prepTargets) {
                        source.preparations.cancel(prep.id);
                    }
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
            String detail = "将取消当前筛选范围内 " + total + " 项未完成任务"
                    + "（接收 " + incomingTargets.size() + " 项、已发邀请 " + outgoingTargets.size()
                    + " 项、准备中 " + prepTargets.size() + " 批）。\n"
                    + "已保存、已拒绝及其他会话的任务不受影响，本机原文件保留。";
            a.fileActionsUi.confirm("取消当前范围未完成任务？", detail, "取消任务", () -> {
                if (busy || a.service != source) return;
                busy = true;
                execute.run();
            });
        }, () -> busy = false);
    }
}
