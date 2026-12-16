package org.feiqlight.android;

import java.io.File;
import java.io.IOException;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.ReceiveRetry;
import org.feiqlight.android.core.SendRetry;
import org.feiqlight.android.core.TransferStage;

/** 按联系人、日期和附件大小筛选预览并分级清理：记录与本机接收文件分开确认，保护在途、原件与未授权目录。 */
final class HistoryCleanup {
    static final class Filter {
        String peerId;
        Long beforeMillis;
        Long afterMillis;
        long minAttachmentBytes;

        boolean matches(LanNode.Message message) {
            if (message == null) return false;
            if (beforeMillis != null && message.time >= beforeMillis) return false;
            if (afterMillis != null && message.time < afterMillis) return false;
            if (minAttachmentBytes > 0) {
                if (message.files.isEmpty()) return false;
                if (minAttachmentBytes > 1 && maxAttachmentSize(message) < minAttachmentBytes) return false;
            }
            return true;
        }

        static long maxAttachmentSize(LanNode.Message message) {
            long max = 0;
            for (Protocol.Attachment file : message.files) {
                if (file.size > max) max = file.size;
            }
            return max;
        }

        String scopeDescription(String peerLabel) {
            String who = (peerId == null || peerId.isEmpty()) ? "全部联系人"
                    : (peerLabel == null || peerLabel.isEmpty() ? peerId : peerLabel);
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA);
            String date;
            if (beforeMillis == null && afterMillis == null) date = "全部日期";
            else if (beforeMillis != null && afterMillis != null) {
                date = fmt.format(new Date(afterMillis)) + " 至 " + fmt.format(new Date(beforeMillis));
            } else if (beforeMillis != null) date = fmt.format(new Date(beforeMillis)) + " 之前";
            else date = fmt.format(new Date(afterMillis)) + " 之后";
            String size = minAttachmentBytes <= 0 ? "不限大小"
                    : minAttachmentBytes == 1 ? "仅含附件"
                    : "附件 ≥ " + MainActivity.size(minAttachmentBytes);
            return who + " · " + date + " · " + size;
        }
    }

    static final class ReceivedTarget {
        final String peer;
        final long packet;
        final Protocol.Attachment file;
        final File local;
        final String cleanupVersion;
        final long bytes;

        ReceivedTarget(String peer, long packet, Protocol.Attachment file, File local,
                String cleanupVersion, long bytes) {
            this.peer = peer;
            this.packet = packet;
            this.file = file;
            this.local = local;
            this.cleanupVersion = cleanupVersion;
            this.bytes = bytes;
        }
    }

    static final class Preview {
        final Filter filter;
        final String scopeText;
        final Map<String, List<LanNode.Message>> deletableByPeer = new LinkedHashMap<>();
        final List<ReceivedTarget> receivedTargets = new ArrayList<>();
        int deletableRecordCount;
        int protectedBusyRecords;
        int protectedUnauthorizedFiles;
        int protectedOriginalFiles;
        long deletableReceivedBytes;

        Preview(Filter filter, String scopeText) {
            this.filter = filter;
            this.scopeText = scopeText;
        }

        String summaryText() {
            return "筛选范围：" + scopeText
                    + "\n命中聊天记录：" + deletableRecordCount + " 条可删除"
                    + (protectedBusyRecords > 0
                            ? "（已保护 " + protectedBusyRecords + " 条在途/待处理记录）" : "")
                    + "\n命中本机接收文件：" + receivedTargets.size() + " 个可清理（"
                    + MainActivity.size(deletableReceivedBytes) + "）"
                    + (protectedUnauthorizedFiles > 0
                            ? "，已保护 " + protectedUnauthorizedFiles + " 个未授权或已变更文件" : "")
                    + (protectedOriginalFiles > 0
                            ? "；已保护 " + protectedOriginalFiles + " 个发送原件" : "")
                    + "\n说明：删除记录与清理接收文件需分别确认，发送原件与在途任务均受保护。";
        }
    }

    static final class FilesCleanupResult {
        int deleted;
        int skippedBusy;
        int protectedUnauthorized;
        int failed;
        String firstError;
    }

    private HistoryCleanup() {}

    static Preview preview(ChatService service, ChatStore reader, Filter filter, String peerLabel) {
        Filter active = filter == null ? new Filter() : filter;
        Preview preview = new Preview(active, active.scopeDescription(peerLabel));
        List<String> peerIds = new ArrayList<>();
        if (active.peerId != null && !active.peerId.isEmpty()) {
            peerIds.add(active.peerId);
        } else {
            for (ChatStore.Conversation c : reader.conversations()) peerIds.add(c.peer.id());
        }
        Set<File> seenFiles = new HashSet<>();
        for (String peerId : peerIds) {
            List<LanNode.Message> messages = reader.allMessagesForPeer(peerId);
            if (messages.isEmpty()) continue;
            Map<String, ChatStore.TransferState> states = reader.resolveMessageTransfers(peerId, messages);
            for (LanNode.Message message : messages) {
                if (!active.matches(message)) continue;
                if (isMessageBusy(service, peerId, message, states)) {
                    preview.protectedBusyRecords++;
                    continue;
                }
                preview.deletableByPeer.computeIfAbsent(peerId, unused -> new ArrayList<>()).add(message);
                preview.deletableRecordCount++;
                if (message.outgoing) {
                    preview.protectedOriginalFiles += message.localPaths.size();
                    continue;
                }
                for (Protocol.Attachment file : message.files) {
                    if (active.minAttachmentBytes > 1 && file.size < active.minAttachmentBytes) continue;
                    File local = service.receivedFile(peerId, message.number, file);
                    if (!seenFiles.add(local)) continue;
                    try {
                        String version = service.storage.cleanupVersion(local);
                        if (version != null) {
                            long bytes = service.storage.bytes(local);
                            if (active.minAttachmentBytes > 1 && bytes < active.minAttachmentBytes) continue;
                            preview.receivedTargets.add(new ReceivedTarget(
                                    peerId, message.number, file, local, version, bytes));
                            preview.deletableReceivedBytes += bytes;
                        } else if (service.storage.saved(local) != null) {
                            preview.protectedUnauthorizedFiles++;
                        }
                    } catch (IOException | SecurityException error) {
                        preview.protectedUnauthorizedFiles++;
                    }
                }
            }
        }
        return preview;
    }

    static int deleteMatchedRecords(ChatService service, Preview preview) {
        if (preview == null || preview.deletableByPeer.isEmpty()) return 0;
        int deleted = 0;
        try {
            for (Map.Entry<String, List<LanNode.Message>> entry : preview.deletableByPeer.entrySet()) {
                deleted += deletePeerRecords(service, entry.getKey(), entry.getValue(), preview.filter);
            }
            return deleted;
        } finally {
            // 每个联系人单独提交。后续写入失败时，已提交的会话仍要更新预览和历史副本。
            if (deleted > 0) {
                service.historyMirror.changed();
                service.publish();
            }
        }
    }

    private static int deletePeerRecords(ChatService service, String peerId, List<LanNode.Message> planned,
            Filter filter) {
        SQLiteDatabase db = service.store.getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            List<LanNode.Message> rows = new ArrayList<>();
            for (LanNode.Message snapshot : planned) {
                LanNode.Message current = service.store.findMessage(peerId, snapshot.number, snapshot.outgoing);
                if (current != null && filter.matches(current)) rows.add(current);
            }
            Map<String, ChatStore.TransferState> states = service.store.resolveMessageTransfers(peerId, rows);
            rows.removeIf(message -> isMessageBusy(service, peerId, message, states));
            if (!rows.isEmpty()) service.store.deleteMessages(peerId, rows);
            db.setTransactionSuccessful();
            return rows.size();
        } finally {
            db.endTransaction();
        }
    }

    static FilesCleanupResult deleteMatchedReceivedFiles(ChatService service, Preview preview) {
        FilesCleanupResult result = new FilesCleanupResult();
        if (preview == null || preview.receivedTargets.isEmpty()) return result;
        LanNode.Transfer token = new LanNode.Transfer();
        long epoch = service.receiveEpoch();
        List<ChatStore.TransferState> removedStates = new ArrayList<>();
        for (ReceivedTarget target : preview.receivedTargets) {
            String key = ChatService.fileKey(target.peer, target.packet, target.file.id, false);
            if (service.activeReceives.containsKey(key) || !service.receivedFileOperations.add(target.local)) {
                result.skippedBusy++;
                continue;
            }
            try {
                boolean removed = service.receivedFiles.commitDeletion(key, target.peer, target.packet,
                        target.local, true, epoch, target.cleanupVersion, token);
                if (removed) {
                    removedStates.add(new ChatStore.TransferState(key, 0, "本机文件已删除"));
                    result.deleted++;
                } else {
                    result.protectedUnauthorized++;
                }
            } catch (IOException | SQLiteException | SecurityException error) {
                result.failed++;
                if (result.firstError == null) result.firstError = error instanceof SQLiteException
                        ? "聊天记录保存失败，请检查存储空间和权限后重试"
                        : TransferFailureFeedback.formatUserMessage(error, null);
            } finally {
                service.receivedFileOperations.remove(target.local);
            }
        }
        if (result.deleted > 0) {
            service.publish();
            service.main.post(() -> {
                if (!service.receiveCurrent(epoch)) return;
                for (ChatStore.TransferState state : removedStates) service.transfers.restoreProgress(state);
                service.notifyTransfers.run();
            });
        }
        return result;
    }

    private static boolean isMessageBusy(
            ChatService service,
            String peerId,
            LanNode.Message message,
            Map<String, ChatStore.TransferState> states) {
        if (message.outgoing && (TextOutbox.canStop(message) || SendRetry.of(message) == SendRetry.AWAITING_ACK)) {
            return true;
        }
        if (service.receivedFiles.hasWaitingInvitation(peerId, message, states)) return true;
        for (Protocol.Attachment file : message.files) {
            String key = ChatService.fileKey(peerId, message.number, file.id, message.outgoing);
            if (!message.outgoing && service.activeReceives.containsKey(key)) return true;
            ChatService.FileProgress live = service.progress(peerId, message.number, file.id, message.outgoing);
            String state = live != null ? live.state
                    : (states.get(key) != null ? states.get(key).state : message.state);
            if (TransferStage.active(state)) return true;
            if (!message.outgoing && live != null && live.retryPolicy == ReceiveRetry.INVITATION) return true;
            if (message.outgoing && service.node != null
                    && service.node.hasActiveOutgoingTransfer(peerId, message.number)) {
                return true;
            }
        }
        return false;
    }
}
