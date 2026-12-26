package org.feiqlight.android;

import android.content.SharedPreferences;
import android.database.sqlite.SQLiteException;
import android.net.Uri;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.feiqlight.android.core.*;
import org.json.JSONException;
import org.json.JSONObject;

/** 负责已接收文件列表、转发、附件与消息清理、存储统计、迁移与缓存回收。 */
final class ReceivedFilesManager {
    private final ChatService service;

    ReceivedFilesManager(ChatService service) {
        this.service = service;
    }

    void fileTasks(Consumer<List<ChatStore.FileTask>> result) {
        fileTasks(new TaskPageQuery("", "", 0, 0), true, page -> result.accept(page.rows), () -> { });
    }

    void fileTasks(TaskPageQuery query, boolean all, Consumer<TaskPageQuery.Page> result, Runnable failed) {
        // 主线程保存进度对象身份；后台慢查询回来时以期间新发布的保存/删除结果为准。
        Map<String, ChatService.FileProgress> progressBefore = new HashMap<>(service.fileProgress);
        Map<String, String> names = new HashMap<>();
        Map<String, String> avatars = new HashMap<>();
        for (ChatStore.Conversation contact : service.conversations) {
            names.put(contact.peer.id(), contact.displayName());
            avatars.put(contact.peer.id(), contact.peer.avatar);
        }
        if (service.stopped) { failed.run(); return; }
        service.archive.execute(() -> {
            try {
                List<ChatStore.FileTask> guestTasks = new ArrayList<>();
                SharedPreferences guests = service.getSharedPreferences(
                        "guest_received", ChatService.MODE_PRIVATE);
                for (Map.Entry<String, ?> entry : guests.getAll().entrySet()) {
                    if (!entry.getKey().matches("[a-f0-9]{64}") || !(entry.getValue() instanceof String)) {
                        continue;
                    }
                    File local = new File(new File(service.getFilesDir(), "received"), entry.getKey());
                    if (!query.chosen.isEmpty() && !query.chosen.contains(TaskPageQuery.guestKey(local))) continue;
                    long size = local.length();
                    long time = local.lastModified();
                    String relative = null;
                    String metadata = guests.getString("meta:" + entry.getKey(), "");
                    if (!metadata.isEmpty()) {
                        try {
                            JSONObject meta = new JSONObject(metadata);
                            size = Math.max(0, meta.optLong("size", size));
                            time = Math.max(0, meta.optLong("time", time));
                            String path = meta.optString("relativePath", "");
                            if (Protocol.safeRelativePath(path) && path.endsWith("/" + entry.getValue())) {
                                relative = path;
                            }
                        } catch (JSONException error) {
                            service.showError("访客接收记录损坏，已使用本机文件信息：" + entry.getValue());
                        }
                    }
                    Protocol.Attachment file = new Protocol.Attachment(0, (String) entry.getValue(), size, 0);
                    file.relativePath = relative;
                    LanNode.Message message = new LanNode.Message();
                    message.number = Long.parseLong(entry.getKey().substring(0, 15), 16);
                    message.outgoing = false;
                    message.time = time;
                    message.files = Collections.singletonList(file);
                    message.text = "[文件] " + file.name;
                    message.state = "已保存";
                    ChatStore.FileTask task = new ChatStore.FileTask("browser-guests", message, file);
                    task.guestFile = local;
                    guestTasks.add(task);
                }
                TaskPageQuery.Page page;
                try (ChatStore reader = new ChatStore(service)) {
                    page = query.read(service, reader, guestTasks, names, progressBefore, all);
                    if (!all) page.orderedSources = TaskSource.sorted(page.sources, names, avatars);
                }
                // 先越过已排入写线程的保存/删除，再让主线程合并期间已成功发布的状态。
                boolean queued = service.queue(() -> service.main.post(() -> {
                    if (service.stopped) { failed.run(); return; }
                    Set<ChatStore.FileTask> inspected = new LinkedHashSet<>(page.rows);
                    inspected.addAll(page.storageChanges);
                    for (ChatStore.FileTask task : inspected) {
                        if (task.guestFile != null || task.message.outgoing) continue;
                        ChatService.FileProgress previous = service.progress(
                                task.peer, task.message.number, task.file.id, false);
                        String key = ChatService.fileKey(task.peer, task.message.number, task.file.id, false);
                        if (previous != progressBefore.get(key)
                                && previous != null
                                && ChatService.wasStored(previous.state)) {
                            task.stored = !previous.state.equals("本机文件已删除");
                            task.unavailable = false;
                            task.savedProgress = new ChatStore.TransferState(key, previous.percent, previous.state);
                            continue;
                        }
                        if (task.unavailable) continue;
                        String previousState = previous != null
                                ? previous.state
                                : task.savedProgress != null ? task.savedProgress.state : task.message.state;
                        if (!ChatService.wasStored(previousState)) continue;
                        boolean markedDeleted = IncomingBatchState.DELETED.equals(previousState);
                        if (task.stored != markedDeleted) continue;
                        File target = service.receivedFile(task.peer, task.message.number, task.file);
                        if (service.receivedFileOperations.contains(target)) continue;
                        int percent = task.stored ? 100 : 0;
                        String state = task.stored ? IncomingBatchState.SAVED : IncomingBatchState.DELETED;
                        task.savedProgress = new ChatStore.TransferState(key, percent, state);
                        service.transfers.receiveProgress(task.peer, task.message.number, task.file.id, percent,
                                state, 0, null, ReceiveRetry.STOPPED);
                    }
                    result.accept(page);
                }));
                if (!queued) service.main.post(failed);
            } catch (RuntimeException error) {
                if (!service.stopped) service.fail(error);
                service.main.post(failed);
            }
        });
    }

    // 首次收到的邀请可能还没有逐附件进度行。重启会清空 waiting，删除前统一经数据库权威出口核对。
    private boolean hasWaitingInvitation(String peer, List<LanNode.Message> incoming) {
        if (incoming.isEmpty()) return false;
        Map<String, ChatStore.TransferState> states = service.store.resolveMessageTransfers(peer, incoming);
        for (LanNode.Message message : incoming) {
            if (hasWaitingInvitation(peer, message, states)) return true;
        }
        return false;
    }

    boolean hasWaitingInvitation(String peer, LanNode.Message message, Map<String, ChatStore.TransferState> states) {
        if (message.outgoing || IncomingOfferCompletion.ended(message.state)
                || IncomingBatchState.IMPORTED.equals(message.state)) return false;
        for (Protocol.Attachment file : message.files) {
            if (!SecureIdentity.validFingerprint(file.sha256)) continue;
            String key = ChatService.fileKey(peer, message.number, file.id, false);
            ChatStore.TransferState saved = states.get(key);
            if (saved != null && saved.retryPolicy != ReceiveRetry.INVITATION) continue;
            File local = service.receivedFile(peer, message.number, file);
            if (!local.isFile() && service.storage.saved(local) == null) return true;
        }
        return false;
    }

    void deleteAttachmentRecord(LanNode.Peer peer, LanNode.Message message, int fileId) {
        Runnable remove = () -> {
            service.store.deleteAttachmentRecord(peer.id(), message.number, message.outgoing, fileId);
            String key = ChatService.fileKey(peer.id(), message.number, fileId, message.outgoing);
            service.main.post(() -> {
                service.fileProgress.remove(key);
                service.replayProgress.remove(key);
                service.outgoingExists.remove(key);
                service.notifyTransfers.run();
            });
            service.publish();
        };
        if ("已导入记录".equals(message.state)) {
            service.queue(remove);
            return;
        }
        if (!message.outgoing) {
            if (service.receives.joinRejection(peer.id(), message.number, fileId, remove)) return;
            String key = ChatService.fileKey(peer.id(), message.number, fileId, false);
            service.queue(() -> {
                LanNode.Message latest = service.store.findMessage(peer.id(), message.number, false);
                ChatStore.TransferState auth = service.store.authoritativeTransfer(
                        peer.id(), message.number, fileId, false,
                        latest == null ? message.state : latest.state);
                boolean ended = auth != null
                        && (IncomingOfferCompletion.ended(auth.state) || "已导入记录".equals(auth.state));
                service.main.post(() -> {
                    if (service.stopped || service.receives.joinRejection(peer.id(), message.number, fileId, remove)) return;
                    ChatService.FileProgress live = service.progress(peer.id(), message.number, fileId, false);
                    if (!service.activeReceives.containsKey(key) && (ended
                            || live != null && IncomingOfferCompletion.ended(live.state))) {
                        service.waiting.values().removeIf(r -> r.peer.id().equals(peer.id())
                                && r.packet == message.number && r.file.id == fileId);
                        service.queue(remove);
                    } else service.receives.reject(peer, message.number, fileId, remove);
                });
            });
            return;
        }
        service.queue(() -> {
            try {
                LanNode current = service.node;
                ChatStore.TransferState progress = service.store.authoritativeTransfer(
                        peer.id(), message.number, fileId, true, message.state);
                if (current == null
                        && (progress == null || !IncomingOfferCompletion.outgoingTerminal(progress.state))) {
                    throw new IOException("请先连接，再停止此附件的发送并删除记录");
                }
                if (current != null) {
                    current.cancelOutgoingFile(peer.id(), message.number, fileId, message.state, true);
                }
                remove.run();
            } catch (Exception error) {
                service.fail(error);
            }
        });
    }

    void deleteMessages(String peer, List<LanNode.Message> messages, Consumer<Boolean> done) {
        LanNode current = service.node;
        boolean pending = messages.stream().anyMatch(message ->
                service.waiting.values().stream()
                        .anyMatch(r -> !message.outgoing && r.peer.id().equals(peer) && r.packet == message.number)
                || (message.outgoing && current != null && current.hasActiveOutgoingTransfer(peer, message.number))
                || message.files.stream().anyMatch(file -> {
                    if (!message.outgoing) {
                        return service.activeReceives.containsKey(ChatService.fileKey(peer, message.number, file.id, false));
                    }
                    ChatService.FileProgress progress = service.progress(peer, message.number, file.id, true);
                    return progress != null && progress.live && TransferStage.active(progress.state)
                            && service.offering(peer, message.number, file.id);
                }));
        if (pending) {
            service.showError("请先完成、拒绝或取消选中消息的文件任务，再删除记录");
            done.accept(false);
            return;
        }
        List<LanNode.Message> selected = new ArrayList<>(messages);
        service.queue(() -> {
            try {
                LanNode active = service.node;
                List<LanNode.Message> incoming = service.store.selectedIncoming(peer, selected);
                boolean hasActiveOutgoing = selected.stream().anyMatch(message ->
                        message.outgoing && active != null && active.hasActiveOutgoingTransfer(peer, message.number));
                if (hasWaitingInvitation(peer, incoming) || hasActiveOutgoing) {
                    service.showError("请先完成、拒绝或取消选中消息的文件任务，再删除记录");
                    service.main.post(() -> {
                        if (!service.stopped) done.accept(false);
                    });
                    return;
                }
                cancelUndeliveredMessages(peer, selected);
                LanNode.Peer sender = service.store.findPeer(peer);
                service.store.deleteMessages(peer, selected);
                finishDeletedMessages(peer, sender, selected, incoming);
                service.publish();
                service.main.post(() -> {
                    if (!service.stopped) done.accept(true);
                });
            } catch (Exception error) {
                service.fail(error);
                service.main.post(() -> {
                    if (!service.stopped) done.accept(false);
                });
            }
        });
    }

    void cancelUndeliveredMessages(String peer, List<LanNode.Message> selected) throws IOException {
        LanNode active = service.node;
        for (LanNode.Message message : selected) {
            if (message.outgoing && active != null) {
                active.cancelUndeliveredOutgoing(peer, message.number, message.state, false);
            }
        }
        if (active == null) {
            Set<Long> unconfirmed = new HashSet<>(service.store.unconfirmedOutgoingPackets(peer));
            List<Long> packets = selected.stream()
                    .filter(m -> m.outgoing && unconfirmed.contains(m.number))
                    .map(m -> m.number).collect(Collectors.toList());
            LanNode.cancelStoredOffers(new File(service.getFilesDir(), "security"), peer, packets);
        }
    }

    void finishDeletedMessages(String peer, LanNode.Peer sender, List<LanNode.Message> selected,
            List<LanNode.Message> incoming) {
        cleanDeletedHistoryPartials(sender, incoming);
        Set<String> removed = new HashSet<>();
        for (LanNode.Message message : selected) {
            removed.add(peer + "/" + message.number + "/" + message.outgoing);
            if (message.outgoing) service.retrying.remove(peer + "/" + message.number);
        }
        Predicate<String> belongs = key -> {
            int end = key.lastIndexOf('/');
            int file = end < 0 ? -1 : key.lastIndexOf('/', end - 1);
            return file >= 0 && removed.contains(key.substring(0, file) + key.substring(end));
        };
        synchronized (service.outgoingExists) {
            service.outgoingExists.keySet().removeIf(belongs);
        }
        for (String key : service.receivedBefore) {
            if (belongs.test(key)) service.rememberReceivedBefore(key, false);
        }
        service.main.post(() -> {
            service.replayProgress.keySet().removeIf(belongs);
            service.fileProgress.keySet().removeIf(belongs);
            service.notifyTransfers.run();
        });
    }

    void removeConversation(String id, boolean clear, boolean hide, Consumer<Boolean> done) {
        LanNode current = service.node;
        boolean busyOrActive = service.busy()
                || (current != null && current.hasActiveOutgoingTransfer(id))
                || service.waiting.values().stream().anyMatch(r -> r.peer.id().equals(id));
        if (clear && busyOrActive) {
            service.showError("请先完成、拒绝或取消文件任务，再清空记录");
            done.accept(false);
            return;
        }
        if (hide) {
            try {
                LanNode.Peer peer = service.store.findPeer(id);
                if (peer != null && service.clipboardSync.enabled(peer)) service.clipboardSync.setEnabled(peer, false);
            } catch (IOException error) {
                service.fail(error);
                done.accept(false);
                return;
            }
        }
        service.queue(() -> {
            try {
                LanNode active = service.node;
                if (clear && active != null && active.hasActiveOutgoingTransfer(id)) {
                    service.showError("请先完成、拒绝或取消文件任务，再清空记录");
                    service.main.post(() -> done.accept(false));
                    return;
                }
                List<LanNode.Message> incoming = Collections.emptyList();
                LanNode.Peer peer = null;
                if (clear) {
                    incoming = service.store.incomingAttachments(id);
                    if (hasWaitingInvitation(id, incoming)) {
                        service.showError("请先接收或拒绝待接收的文件，再清空记录");
                        service.main.post(() -> done.accept(false));
                        return;
                    }
                    List<Long> packets = service.store.unconfirmedOutgoingPackets(id);
                    if (active != null) active.cancelUndeliveredOutgoingForPeer(id, packets);
                    else LanNode.cancelStoredOffers(new File(service.getFilesDir(), "security"), id, packets);
                    peer = service.store.findPeer(id);
                }
                service.store.remove(id, clear, hide);
                if (clear) {
                    cleanDeletedHistoryPartials(peer, incoming);
                    service.retrying.keySet().removeIf(key -> key.startsWith(id + "/"));
                    synchronized (service.outgoingExists) {
                        service.outgoingExists.keySet().removeIf(key -> key.startsWith(id + "/"));
                    }
                    for (String key : service.receivedBefore) {
                        if (key.startsWith(id + "/")) service.rememberReceivedBefore(key, false);
                    }
                }
                service.publish();
                service.main.post(() -> {
                    if (clear) {
                        service.fileProgress.keySet().removeIf(key -> key.startsWith(id + "/"));
                        service.replayProgress.keySet().removeIf(key -> key.startsWith(id + "/"));
                        service.notifyTransfers.run();
                    }
                    done.accept(true);
                });
            } catch (Exception error) {
                service.fail(error);
                service.main.post(() -> done.accept(false));
            }
        });
    }

    void forward(LanNode.Peer source, LanNode.Message message, LanNode.Peer target, Consumer<Boolean> done) {
        if (message.files.isEmpty()) {
            service.send(target, message.text, false, done);
            return;
        }
        if (service.stopped || !service.online()) {
            service.main.post(() -> done.accept(false));
            service.showError("请先连接局域网");
            return;
        }
        try {
            service.requireNode().requireSecurePeer(target);
        } catch (IOException error) {
            service.showError(error.getMessage());
            service.main.post(() -> done.accept(false));
            return;
        }
        AtomicBoolean success = new AtomicBoolean();
        Set<File> reading = new HashSet<>();
        if (!message.outgoing) {
            for (Protocol.Attachment file : message.files) {
                File local = service.receivedFile(source, message.number, file);
                if (reading.contains(local)) continue;
                if (!service.receivedFileOperations.add(local)) {
                    service.receivedFileOperations.removeAll(reading);
                    service.showError("此文件正在接收或处理，请稍后转发");
                    done.accept(false);
                    return;
                }
                reading.add(local);
            }
        }
        service.transferJob(task -> {
            List<File> files = new ArrayList<>();
            try {
                // 转发不走普通输入发送的草稿清理路径；为目标重新生成消息号及授权。
                if (message.outgoing && message.localPaths.size() != message.files.size()) {
                    throw new IOException("旧发送记录没有原文件位置，请重新选择原文件发送");
                }
                int index = 0;
                for (Protocol.Attachment attachment : message.files) {
                    ChatService.checkTransfer(task);
                    if (!Protocol.safeName(attachment.name)) throw new IOException("附件名称不安全");
                    String origin = message.outgoing ? message.localPaths.get(index++) : null;
                    File local = message.outgoing
                            ? new File(origin)
                            : service.receivedFile(source, message.number, attachment);
                    Uri exported = origin != null && origin.startsWith("uri:")
                            ? Uri.parse(origin.substring(4))
                            : !message.outgoing && !local.isFile() ? service.storage.existingSaved(local) : null;
                    if (exported == null && (!local.isFile() || local.length() != attachment.size)) {
                        throw new IOException("附件尚未接收或本机文件已删除，请先接收或重新选择文件");
                    }
                    // 与普通批量发送一样逐文件隔离；同名附件仍保留原名和独立授权。
                    File folder = new File(service.directory("offers"), UUID.randomUUID().toString());
                    if (!folder.mkdir()) throw new IOException("无法暂存转发附件");
                    File copy = new File(folder, attachment.name);
                    files.add(copy);
                    try (InputStream input = exported == null
                                    ? new FileInputStream(local)
                                    : service.getContentResolver().openInputStream(exported);
                            OutputStream output = new FileOutputStream(copy)) {
                        service.copy(input, output, task, LanNode.availableSpace(folder), "暂存空间不足");
                    }
                    if (copy.length() != attachment.size) {
                        throw new IOException("附件大小已改变，请重新选择文件发送");
                    }
                    if (attachment.sha256 != null
                            && !SecureIdentity.hashFile(copy).equals(attachment.sha256)) {
                        throw new IOException("附件内容已改变，请重新选择文件发送");
                    }
                }
                ChatService.checkTransfer(task);
                service.sendContent(target, message.text, files, null);
                success.set(true);
            } finally {
                if (!success.get()) {
                    IOException cleanupFailure = null;
                    for (File file : files) {
                        try {
                            Files.deleteIfExists(file.toPath());
                            Files.deleteIfExists(file.getParentFile().toPath());
                        } catch (IOException error) {
                            if (cleanupFailure == null) {
                                cleanupFailure = new IOException(
                                        "转发失败，部分暂存副本未清除，可在设置中清理发送缓存");
                            }
                            cleanupFailure.addSuppressed(error);
                        }
                    }
                    if (cleanupFailure != null) throw cleanupFailure;
                }
            }
        }, () -> {
            service.receivedFileOperations.removeAll(reading);
            service.main.post(() -> done.accept(success.get()));
        }, "文件任务已完成", "已取消，可重新操作");
    }

    boolean reserveDeletion(File local) {
        ChatService.ReceiveRequest pending = service.waiting.get(local.getName());
        if (pending != null && pending.admission != ReceiveScheduler.Admission.AUTOMATIC) return false;
        ChatService.FileProgress progress = pending == null
                ? null
                : service.progress(pending.peer.id(), pending.packet, pending.file.id, false);
        return (progress == null || !progress.state.equals("排队中"))
                && service.receivedFileOperations.add(local);
    }

    boolean commitDeletion(String key, String peer, long packet, File local, boolean removeFromDisk, long epoch,
            String reviewedVersion, LanNode.Transfer task)
            throws IOException {
        if (!service.receiveCurrent(epoch)) return false;
        if (removeFromDisk && reviewedVersion != null
                && !reviewedVersion.equals(service.storage.cleanupVersion(local))) return false;
        if (!service.store.commitReceivedFileDeletion(key, peer, packet)) {
            throw new IOException("附件记录已变更，请刷新后重试");
        }
        if (!removeFromDisk) return true;
        try {
            if (reviewedVersion == null) service.storage.delete(local);
            else if (!service.storage.deleteReviewed(local, reviewedVersion, task)) {
                if (!service.store.transfer(key, peer, packet, 100, "已保存", false, ReceiveRetry.STOPPED)) {
                    throw new IOException("文件已保留，附件记录已变更，请刷新后重试");
                }
                return false;
            }
        } catch (IOException | RuntimeException failure) {
            if (local.isFile() || service.storage.saved(local) != null) {
                if (!service.store.transfer(key, peer, packet, 100, "已保存", false, ReceiveRetry.STOPPED)) {
                    throw new IOException("文件仍保留，附件记录已变更，请刷新后重试", failure);
                }
            }
            throw failure;
        }
        return true;
    }

    void deleteReceivedFile(LanNode.Peer peer, long packet, Protocol.Attachment file) {
        if (service.stopped || service.disconnecting) {
            service.showError("文件服务已停止，请重新连接");
            return;
        }
        File local = service.receivedFile(peer, packet, file);
        if (!reserveDeletion(local)) {
            service.showError("此文件正在接收或处理，请完成后再删除");
            return;
        }
        String key = ChatService.fileKey(peer.id(), packet, file.id, false);
        CommitPublish.commitAsync(service,
                epoch -> commitDeletion(key, peer.id(), packet, local, true, epoch, null, null), () -> {
            service.waiting.remove(local.getName());
            service.transfers.restoreProgress(new ChatStore.TransferState(key, 0, "本机文件已删除"));
            if (peer.id().equals(service.activePeer)) service.transfers.dismissOutcome();
            service.changed();
        }, () -> {
            service.receivedFileOperations.remove(local);
            service.drainReceives();
        });
    }

    void deleteReceivedFiles(
            String peer, List<LanNode.Message> messages, Consumer<ChatService.BatchFileDeleteResult> done) {
        if (service.stopped || service.disconnecting) {
            service.showError("文件服务已停止，请重新连接");
            return;
        }
        List<LanNode.Message> selected = new ArrayList<>();
        for (LanNode.Message message : messages) {
            if (!message.outgoing && !message.files.isEmpty()) selected.add(message.copy());
        }
        Set<File> reserved = new HashSet<>();
        Set<File> skipped = new HashSet<>();
        for (LanNode.Message message : selected) {
            for (Protocol.Attachment file : message.files) {
                File local = service.receivedFile(peer, message.number, file);
                if (reserved.contains(local) || skipped.contains(local)) continue;
                if (reserveDeletion(local)) reserved.add(local);
                else skipped.add(local);
            }
        }
        Map<String, ChatService.FileProgress> progressSnapshot = new HashMap<>(service.fileProgress);
        long epoch = service.receiveEpoch();
        Runnable release = () -> {
            service.receivedFileOperations.removeAll(reserved);
            service.drainReceives();
        };
        boolean queued = service.queue(() -> {
            Map<File, ChatStore.TransferState> removed = new LinkedHashMap<>();
            ChatService.BatchFileDeleteResult result = null;
            try {
                if (!service.receiveCurrent(epoch)) return;
                List<LanNode.Message> storedMessages = service.store.selectedIncoming(peer, selected);
                Set<String> storedTransfers = new HashSet<>();
                for (ChatStore.TransferState stored :
                        service.store.resolveMessageTransfers(peer, storedMessages).values()) {
                    if (ChatService.wasStored(stored.state)) storedTransfers.add(stored.key);
                }
                Set<String> seen = new HashSet<>();
                int deleted = 0;
                int skippedDeleted = 0;
                int unreceived = 0;
                for (LanNode.Message message : storedMessages) {
                    for (Protocol.Attachment file : message.files) {
                        String key = ChatService.fileKey(peer, message.number, file.id, false);
                        if (!seen.add(key)) continue;
                        File target = service.receivedFile(peer, message.number, file);
                        if (!reserved.contains(target)) continue;
                        if (!service.receiveCurrent(epoch)) return;
                        boolean exists = service.storage.exists(target);
                        if (!exists) {
                            if (service.storage.saved(target) != null) {
                                throw new IOException("保存目录授权已失效，文件未删除，请重新授权后重试");
                            }
                            ChatService.FileProgress previous = progressSnapshot.get(key);
                            if (!ChatService.wasStored(message.state)
                                    && !storedTransfers.contains(key)
                                    && (previous == null || !ChatService.wasStored(previous.state))) {
                                unreceived++;
                                continue;
                            }
                        }
                        if (!commitDeletion(key, peer, message.number, target, exists, epoch, null, null)) return;
                        removed.put(target, new ChatStore.TransferState(key, 0, "本机文件已删除"));
                        if (exists) deleted++;
                        else skippedDeleted++;
                    }
                }
                result = new ChatService.BatchFileDeleteResult(
                        deleted, skippedDeleted, unreceived, skipped.size());
            } catch (IOException | SQLiteException error) {
                if (service.receiveCurrent(epoch)) service.fail(error);
            } finally {
                ChatService.BatchFileDeleteResult completed = result;
                service.main.post(() -> {
                    try {
                        if (!service.receiveCurrent(epoch)) return;
                        removed.forEach((target, state) -> {
                            service.waiting.remove(target.getName());
                            service.transfers.restoreProgress(state);
                        });
                        service.changed();
                        service.notifyTransfers.run();
                        if (completed != null) done.accept(completed);
                    } finally {
                        release.run();
                    }
                });
            }
        });
        if (!queued) release.run();
    }

    boolean removeGuestRecord(ChatStore.FileTask row, long epoch) throws IOException {
        SharedPreferences guests = service.getSharedPreferences("guest_received", ChatService.MODE_PRIVATE);
        String key = row.guestFile.getName();
        String metaKey = "meta:" + key;
        synchronized (guests) {
            String name = guests.getString(key, null);
            String meta = guests.getString(metaKey, null);
            if (!row.file.name.equals(name) || !service.receiveCurrent(epoch)) return false;
            if (guests.edit().remove(key).remove(metaKey).commit()) return true;
            // commit 失败时内存可能已经更新，恢复原值后才让下一次任务查询读取。
            if (!guests.edit().putString(key, name).putString(metaKey, meta).commit()) {
                throw new IOException("访客记录恢复写入失败，请检查存储空间后重试");
            }
            throw new IOException("访客记录删除失败，请检查存储空间后重试");
        }
    }

    void deleteGuestFile(File guestFile) {
        if (service.stopped || service.disconnecting) {
            service.showError("文件服务已停止，请重新连接");
            return;
        }
        if (!reserveDeletion(guestFile)) {
            service.showError("此文件正在处理，请完成后再删除");
            return;
        }
        CommitPublish.commitAsync(service, epoch -> {
            SharedPreferences guests = service.getSharedPreferences(
                    "guest_received", ChatService.MODE_PRIVATE);
            if (!guests.contains(guestFile.getName())) {
                throw new IOException("文件尚未完成保存，请完成后再删除");
            }
            service.storage.delete(guestFile);
        }, () -> {
            service.transfers.dismissOutcome();
            service.changed();
            service.notifyTransfers.run();
        }, () -> service.receivedFileOperations.remove(guestFile));
    }

    private void cleanDeletedHistoryPartials(LanNode.Peer peer, List<LanNode.Message> incoming) {
        if (peer == null) return;
        Exception failure = null;
        for (LanNode.Message message : incoming) {
            if (IncomingBatchState.IMPORTED.equals(message.state)) continue;
            for (Protocol.Attachment file : message.files) {
                File target = service.receivedFile(peer, message.number, file);
                try {
                    if (!target.isFile()) LanNode.discardPartial(peer, message.number, file, target);
                } catch (IOException | SecurityException error) {
                    if (failure == null) failure = error;
                }
            }
        }
        if (failure != null) service.showError("记录已删除，部分断点未能清理：" + failure.getMessage());
    }
}
