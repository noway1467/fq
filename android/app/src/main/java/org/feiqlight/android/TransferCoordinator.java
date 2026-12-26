package org.feiqlight.android;

import android.Manifest;
import android.app.NotificationManager;
import android.content.pm.PackageManager;
import android.os.Build;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.feiqlight.android.core.*;

/** 负责消息入站、文本发送、传输任务调度、进度推送、流拷贝与历史查询。 */
final class TransferCoordinator {
    private final ChatService service;
    private final HistoryQueryCoordinator historyQueries;
    final ResumeProgress resumed = new ResumeProgress();
    final TextOutbox textOutbox;
    private final Map<String, AtomicReference<Runnable>> outgoingSamples = new HashMap<>();

    TransferCoordinator(ChatService service) {
        this.service = service;
        this.historyQueries = new HistoryQueryCoordinator(service);
        textOutbox = new TextOutbox(service);
    }

    void outgoingProgress(
            LanNode.Peer peer, long packet, long file, int percent, String state, double speed, long epoch) {
        String key = ChatService.fileKey(peer.id(), packet, file, true);
        Runnable deliver = () -> {
            if (!service.currentConnection(epoch)) return;
            Boolean present = service.outgoingExists.get(key);
            if (present == null) {
                LanNode.Message message = service.store.findMessage(peer.id(), packet, true);
                present = message != null && message.files.stream().anyMatch(item -> item.id == file);
                service.outgoingExists.put(key, present);
            }
            if (present) {
                service.main.post(() -> {
                    if (service.currentConnection(epoch) && Boolean.TRUE.equals(service.outgoingExists.get(key))) {
                        fileProgress(peer.id(), packet, file, true, percent, state, speed, null);
                    }
                });
            }
        };
        synchronized (outgoingSamples) {
            if (!TransferStage.movingBytes(state)) {
                outgoingSamples.remove(key);
                service.queue(deliver);
                return;
            }
            AtomicReference<Runnable> previous = outgoingSamples.get(key);
            if (previous != null) {
                previous.set(deliver);
                return;
            }
            AtomicReference<Runnable> sample = new AtomicReference<>(deliver);
            outgoingSamples.put(key, sample);
            service.queue(() -> {
                synchronized (outgoingSamples) {
                    outgoingSamples.remove(key, sample);
                }
                sample.get().run();
            });
        }
    }

    private static final class ProgressWrite {
        ChatService.FileProgress latest;
        ProgressWrite(ChatService.FileProgress sample) { latest = sample; }
    }
    private final Map<String, ProgressWrite> progressWrites = new HashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean terminalProgressPending =
            new java.util.concurrent.atomic.AtomicBoolean();

    boolean consumeTerminalProgress() {
        return terminalProgressPending.getAndSet(false);
    }

    ChatService.FileProgress fileProgress(
            String peer, long packet, long file, boolean outgoing,
            int percent, String state, double bytesPerSecond, LanNode.Transfer task) {
        return fileProgress(peer, packet, file, outgoing, percent, state, bytesPerSecond, task,
                outgoing ? ReceiveRetry.STOPPED : ReceiveRetry.legacy(state));
    }

    ChatService.FileProgress receiveProgress(String peer, long packet, long file, int percent, String label,
            double speed, LanNode.Transfer task, ReceiveRetry policy) {
        return fileProgress(peer, packet, file, false, percent, label, speed, task, policy);
    }

    private ChatService.FileProgress fileProgress(String peer, long packet, long file, boolean outgoing,
            int percent, String state, double bytesPerSecond, LanNode.Transfer task, ReceiveRetry policy) {
        String key = ChatService.fileKey(peer, packet, file, outgoing);
        ProgressWrite pending = progressWrites.get(key);
        ChatService.FileProgress previous = pending == null ? service.fileProgress.get(key) : pending.latest;
        boolean transientReceive = !outgoing && !IncomingOfferCompletion.ended(state);
        if (transientReceive && service.incomingOfferCanceled(peer, packet, file)) return null;
        if (outgoing && TransferStage.REPLAY_INTERRUPTED.equals(state)) {
            service.replayProgress.remove(key);
            notifyProgress();
            return null;
        }
        if (!IncomingOfferCompletion.canDisplayProgress(outgoing, previous == null ? null : previous.state, state)) return null;
        ChatService.FileProgress next = new ChatService.FileProgress(
                Math.max(0, Math.min(100, percent)), state, bytesPerSecond, task, true, policy);
        if (outgoing && TransferStage.replay(state)) {
            service.replayProgress.put(key, next);
            watchRate(service.replayProgress, key, next);
            notifyProgress();
            return next;
        }
        service.replayProgress.remove(key);
        boolean terminal = TransferFailureFeedback.isTerminalProgressState(state);
        if (!terminal && previous != null
                && previous.task == task
                && previous.percent == next.percent
                && previous.state.equals(state)
                && previous.retryPolicy == policy
                && !previous.waitingForData
                && TransferFailureFeedback.sameDisplayedRate(previous.bytesPerSecond, next.bytesPerSecond)) {
            if (pending == null) watchRate(service.fileProgress, key, previous);
            return previous;
        }
        if (previous != null && previous.state.equals(state) && previous.retryPolicy == policy
                && previous.percent / 10 == next.percent / 10) {
            if (pending == null) publishProgress(key, next);
            else pending.latest = next;
            return next;
        }
        // 同一进度段内的采样合并。数据库拒绝旧状态时，只发布实际保留的记录。
        ProgressWrite write = new ProgressWrite(next);
        boolean redownload = !outgoing && service.receivedBefore.contains(key);
        progressWrites.put(key, write);
        if (!service.queue(() -> {
            boolean accepted;
            ChatStore.TransferState retained = null;
            try {
                accepted = service.store.transfer(key, peer, packet, next.percent, state, redownload, policy);
                if (accepted && !outgoing && "已保存".equals(state)) service.rememberReceivedBefore(key, false);
                if (!accepted) {
                    LanNode.Message row = service.store.findMessage(peer, packet, outgoing);
                    if (row != null && row.files.stream().anyMatch(item -> item.id == file)) {
                        retained = service.store.authoritativeTransfer(peer, packet, (int) file, outgoing, row.state);
                    }
                }
            } catch (RuntimeException error) {
                service.main.post(() -> progressWrites.remove(key, write));
                throw error;
            }
            ChatStore.TransferState stored = retained;
            service.main.post(() -> {
                progressWrites.remove(key, write);
                if (service.stopped) return;
                if (accepted) publishProgress(key, write.latest);
                else if (stored != null) restoreProgress(stored);
                else publishProgress(key, null);
            });
        })) progressWrites.remove(key, write);
        return next;
    }

    void restoreProgress(ChatStore.TransferState state) {
        publishProgress(state.key, state.snapshot());
    }

    private void publishProgress(String key, ChatService.FileProgress progress) {
        if (progress != null && progress.retryPolicy == ReceiveRetry.STOPPED) {
            synchronized (service.autoRetriedReceives) {
                service.autoRetriedReceives.remove(key);
            }
        }
        resumed.update(key, progress);
        service.fileProgress.remove(key);
        if (progress != null) {
            service.fileProgress.put(key, progress);
            watchRate(service.fileProgress, key, progress);
        }
        while (service.fileProgress.size() > 2000) service.fileProgress.remove(service.fileProgress.keySet().iterator().next());
        boolean immediate = progress == null || TransferFailureFeedback.isTerminalProgressState(progress.state);
        if (immediate) terminalProgressPending.set(true);
        notifyProgress(immediate);
        if (progress != null && "排队中".equals(progress.state)) service.drainReceives();
    }

    private void watchRate(Map<String, ChatService.FileProgress> samples, String key, ChatService.FileProgress sample) {
        if (sample.bytesPerSecond <= 0 || !TransferStage.movingBytes(sample.state)) return;
        service.main.postDelayed(() -> {
            if (service.stopped || samples.get(key) != sample) return;
            sample.bytesPerSecond = 0;
            sample.waitingForData = true;
            notifyProgress(false);
        }, 3000);
    }

    private void notifyProgress() {
        notifyProgress(false);
    }

    private void notifyProgress(boolean immediate) {
        // 终态立即刷新；连续大文件进度按 60ms 限频，避免刷屏同时保持可见进度流畅。
        if (immediate) {
            service.main.removeCallbacks(service.notifyTransfers);
            service.transferNotificationQueued = true;
            service.main.post(service.notifyTransfers);
            return;
        }
        if (!service.transferNotificationQueued) {
            service.transferNotificationQueued = true;
            service.main.postDelayed(service.notifyTransfers, 60);
        }
    }

    void cancelOutgoingFile(String peer, LanNode.Message message, int fileId, Consumer<Boolean> done) {
        service.queue(() -> {
            try {
                boolean canceled = service.requireNode().cancelOutgoingFile(
                        peer, message.number, fileId, message.state, true);
                if (!canceled) service.showError("此文件已完成或已取消");
                service.publish();
                service.main.post(() -> {
                    if (!service.stopped) done.accept(canceled);
                });
            } catch (Exception error) {
                service.fail(error);
                service.main.post(() -> {
                    if (!service.stopped) done.accept(false);
                });
            }
        });
    }

    void publishOutgoingStop(ChatStore.OutgoingStopCommit committed, String state) {
        service.main.post(() -> {
            if (service.stopped) return;
            for (String key : committed.writtenKeys) {
                service.replayProgress.remove(key);
                restoreProgress(new ChatStore.TransferState(key, 0, state));
            }
        });
        service.publish();
    }

    void stopOutgoingRetry(String peer, LanNode.Message message, Consumer<Boolean> done) {
        service.queue(() -> {
            try {
                if (message.textRecipient != null && message.files.isEmpty()) {
                    cancelOutgoing(peer, message, done);
                    return;
                }
                String key = peer + "/" + message.number;
                ChatStore.OutgoingStopCommit committed = service.store.stopOutgoingRetry(peer, message.number);
                if (!committed.committed) {
                    service.main.post(() -> {
                        if (!service.stopped && done != null) done.accept(false);
                    });
                    return;
                }
                service.retrying.remove(key);
                synchronized (service.autoRetriedSends) {
                    service.autoRetriedSends.remove(key);
                }
                LanNode current = service.node;
                try {
                    if (current != null) current.cancelOutgoing(peer, message.number, message.state, true);
                } finally {
                    publishOutgoingStop(committed, "已取消发送");
                }
                service.main.post(() -> {
                    if (!service.stopped && done != null) done.accept(true);
                });
            } catch (Exception error) {
                service.fail(error);
                service.main.post(() -> {
                    if (!service.stopped && done != null) done.accept(false);
                });
            }
        });
    }

    void cancelOutgoing(String peer, LanNode.Message message, Consumer<Boolean> done) {
        service.queue(() -> {
            try {
                LanNode current = service.node;
                if (message.textRecipient != null) {
                    LanNode.Message latest = service.store.findMessage(peer, message.number, true);
                    boolean stopped = latest != null && TextOutbox.canStop(latest);
                    if (stopped) {
                        service.retrying.remove(peer + "/" + message.number);
                        boolean active = current != null && current.cancelOutgoing(peer, message.number, latest.state, false);
                        stopped = (active || !"等待确认".equals(latest.state))
                                && service.store.changeTextState(peer, message.number, latest.state, "已取消发送", SendRetry.STOPPED);
                        service.publish();
                    }
                    boolean result = stopped;
                    service.main.post(() -> done.accept(result));
                    return;
                }
                if (current == null) {
                    service.showError("请先连接局域网");
                    service.main.post(() -> {
                        if (!service.stopped) done.accept(false);
                    });
                    return;
                }
                boolean canceled = current.cancelOutgoing(peer, message.number, message.state, true);
                if (canceled) {
                    LanNode.Message stored = service.store.findMessage(peer, message.number, true);
                    if (stored != null && !("已送达".equals(stored.state) || "已取消发送".equals(stored.state))) {
                        SendRetry.STOPPED.set(stored, "已取消发送");
                        LanNode.Peer target = service.store.conversations().stream()
                                .filter(item -> item.peer.id().equals(peer))
                                .map(item -> item.peer)
                                .findFirst().orElse(null);
                        if (target != null) {
                            service.store.message(target, stored, true, peer.equals(service.activePeer));
                        }
                    }
                    service.publish();
                    service.main.post(() -> {
                        if (!service.stopped) done.accept(true);
                    });
                } else {
                    service.showError("此消息已发送完成或已结束，无需取消");
                    service.main.post(() -> {
                        if (!service.stopped) done.accept(false);
                    });
                }
            } catch (Exception error) {
                service.fail(error);
                service.main.post(() -> {
                    if (!service.stopped) done.accept(false);
                });
            }
        });
    }

    boolean commitOutgoing(LanNode.Peer peer, LanNode.Message message, long epoch) throws IOException {
        if (!service.currentConnection(epoch)) throw new IOException("连接已断开");
        if (!service.store.message(peer, message, false, peer.id().equals(service.activePeer),
                () -> service.preparations.drafts.committed(peer, message)))
            throw new IOException("消息编号已使用");
        service.queue(() -> afterMessageStored(peer, message, false, epoch, true));
        return true;
    }

    void incoming(LanNode.Peer peer, LanNode.Message message, boolean update, long epoch) {
        Supplier<Boolean> persist = () -> persistMessage(peer, message, update);
        Consumer<Boolean> publish = inserted -> afterMessageStored(peer, message, update, epoch, inserted);
        if (message.outgoing || update) service.queue(() -> publish.accept(persist.get()));
        else commitIncoming(epoch, persist, publish);
    }

    <T> void commitIncoming(long epoch, Supplier<T> persist, Consumer<T> afterCommit) {
        CommitPublish.commitBlocking(service, epoch, persist, afterCommit);
    }

    private boolean persistMessage(LanNode.Peer peer, LanNode.Message message, boolean update) {
        if (!message.outgoing && message.replyPacket > 0) {
            LanNode.Message original = service.store.findMessage(peer.id(), message.replyPacket, message.replyOutgoing);
            String localName = service.getSharedPreferences("settings", 0).getString("name", Build.MODEL);
            message.replySender = message.replyOutgoing ? localName : peer.name;
            message.replyPreview = original == null ? "原消息未在本机历史中" : ChatService.replySummary(original);
        }
        return service.store.message(peer, message, update, peer.id().equals(service.activePeer));
    }

    private void afterMessageStored(
            LanNode.Peer peer, LanNode.Message message, boolean update, long epoch, boolean inserted) {
        if (inserted && message.outgoing) {
            for (Protocol.Attachment file : message.files) {
                service.outgoingExists.put(ChatService.fileKey(peer.id(), message.number, file.id, true), true);
            }
        }
        if (inserted && !message.outgoing && service.incomingOfferCanceled(peer.id(), message.number)) {
            service.receives.finishIncomingOffer(peer, message.number, "对方已取消发送", null);
        } else {
            service.publish();
        }
        if (update && message.outgoing) {
            if (SendRetry.of(message) == SendRetry.STOPPED || SendRetry.of(message) == SendRetry.MANUAL) {
                synchronized (service.autoRetriedSends) {
                    service.autoRetriedSends.remove(peer.id() + "/" + message.number);
                }
            }
            if (message.textRecipient != null && "已送达".equals(message.state)) service.scheduleAutoRetry();
            else service.retryAfterTask();
        }
        if (inserted && !message.outgoing) {
            for (Protocol.Attachment file : message.files) {
                if (service.incomingOfferCanceled(peer.id(), message.number, file.id)
                        && !service.incomingOfferCanceled(peer.id(), message.number)) {
                    service.receives.finishIncomingOffer(peer, message.number, "对方已取消发送", null, file.id);
                }
            }
        }
        if (inserted && !update && message.outgoing) {
            service.main.post(() -> {
                if (service.currentConnection(epoch)) {
                    for (ChatService.Observer observer : new ArrayList<>(service.observers)) {
                        observer.sent(peer.id());
                    }
                }
            });
        }
        if (inserted && !update && !message.outgoing) {
            service.main.post(() -> {
                if (!service.receiveCurrent(epoch) || service.incomingOfferCanceled(peer.id(), message.number)) return;
                service.receives.enqueue(peer, message);
                boolean canNotify = Build.VERSION.SDK_INT < 33 || service.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        == PackageManager.PERMISSION_GRANTED;
                if (!peer.id().equals(service.activePeer) && canNotify) {
                    String sender = service.conversations.stream().filter(c -> c.peer.id().equals(peer.id()))
                            .map(ChatStore.Conversation::displayName).findFirst().orElse(peer.name);
                    String body = message.files.isEmpty() ? "收到一条局域网消息" :
                            service.storage.automatic() ? "收到文件，正在自动接收" : "收到文件邀请";
                    service.getSystemService(NotificationManager.class).notify(
                            2, service.connections.notification("messages", sender, body, false));
                }
            });
        }
    }

    void publish() {
        LanNode current = service.node;
        Map<String, LanNode.Peer> live = new HashMap<>();
        if (current != null) {
            List<LanNode.Peer> peers = current.peers();
            service.store.peers(peers);
            for (LanNode.Peer peer : peers) live.put(peer.id(), peer);
        }
        service.autoRetry.updateOnlinePeers(live);
        service.receives.outbox.peersChanged(current, live);
        service.preparations.recovery.peersChanged(current, live);
        List<ChatStore.Conversation> list = service.store.conversations();
        for (ChatStore.Conversation item : list) {
            if (live.containsKey(item.peer.id())) item.peer = live.get(item.peer.id());
        }
        // 在线状态只参与展示排序，不改写消息时间；置顶即使离线也留在普通会话之前。
        list.sort(Comparator.comparingInt((ChatStore.Conversation c) -> c.pinned ? 0 : c.peer.online ? 1 : 2)
                .thenComparing(Comparator.comparingLong((ChatStore.Conversation c) -> c.time).reversed())
                .thenComparing(ChatStore.Conversation::displayName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(c -> c.peer.id()));
        service.main.post(() -> {
            if (!service.stopped) {
                service.conversations = list;
                service.changed();
            }
        });
    }

    void send(LanNode.Peer peer, String text, boolean fromEditor, Consumer<Boolean> done) {
        if (peer.id().equals(service.activePeer)) dismissOutcome();
        DraftStore drafts = new DraftStore(service);
        DraftStore.Snapshot sent = fromEditor ? drafts.snapshot(peer.id()) : null;
        LanNode.Message reply = fromEditor ? service.replyTarget(peer.id()) : null;
        if (service.stopped) {
            service.main.post(() -> done.accept(false));
            return;
        }
        boolean shortText = !MessageText.asFile(text);
        LanNode.Peer target = new LanNode.Peer(peer.endpoint, peer.login, peer.host, peer.name, peer.group);
        target.conversationId = peer.id();
        target.deviceId = peer.deviceId;
        target.fingerprint = peer.fingerprint;
        boolean queueText = shortText && textOutbox.selectable(target);
        try {
            service.io.execute(() -> {
                try {
                    if (queueText) textOutbox.submit(target, text, reply);
                    else {
                        LanNode current = service.requireNode();
                        int epoch = current.transportEpoch();
                        if (current.isPeerTrusted(target) && !current.refreshSendTarget(target, epoch)) {
                            throw new IOException("联系人离线，请等待对方上线");
                        }
                        if (shortText) current.sendReply(target, text, Collections.emptyList(), reply, null);
                        else service.sendContent(target, text, Collections.emptyList(), reply);
                    }
                    service.main.post(() -> {
                        if (sent != null && sent.text.equals(text)) drafts.clearIfUnchanged(peer.id(), sent);
                        if (fromEditor) service.clearReply(peer.id(), reply);
                        service.changed();
                        done.accept(true);
                    });
                } catch (Exception error) {
                    service.fail(error);
                    service.main.post(() -> done.accept(false));
                }
            });
        } catch (RejectedExecutionException error) {
            service.main.post(() -> done.accept(false));
        }
    }

    void sendContent(LanNode.Peer peer, String text, List<File> files, LanNode.Message reply)
            throws IOException {
        LanNode current = service.requireNode();
        if (!MessageText.asFile(text)) {
            current.sendReply(peer, text, files, reply, null);
            return;
        }
        current.requireSecurePeer(peer);
        if (text.length() > MessageText.INPUT_LIMIT || text.indexOf(0) >= 0) {
            throw new IOException("正文超过 1,048,576 个字符或含有空字符，请直接选择文件发送");
        }
        if (files.size() >= 20) {
            throw new IOException("超长正文需要一个 TXT 附件位置，请最多选择 19 个其他文件");
        }
        ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text));
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        service.cleanStaging();
        File offers = service.directory("offers");
        long used = 0;
        File[] folders = offers.listFiles();
        if (folders == null) throw new IOException("无法读取发送缓存");
        for (File folder : folders) {
            File[] entries = folder.listFiles();
            if (entries == null) continue;
            for (File entry : entries) {
                if (entry.getName().startsWith("消息-") && entry.getName().endsWith(".txt")) {
                    used += entry.length();
                }
            }
        }
        if (used + bytes.length > 64L * 1024 * 1024) {
            throw new IOException("长文本缓存已达 64 MiB，请在设置中清理发送缓存后重试");
        }
        LanNode.requireSpace(offers, bytes.length);
        File folder = new File(offers, UUID.randomUUID().toString());
        if (!folder.mkdir()) throw new IOException("无法暂存长文本");
        File file = new File(folder, "消息-" + System.currentTimeMillis() + ".txt");
        boolean sent = false;
        try {
            try (OutputStream output = new FileOutputStream(file)) {
                output.write(bytes);
            }
            List<File> all = new ArrayList<>(files);
            all.add(file);
            current.sendReply(peer, "长文本已转为 TXT，打开附件查看完整内容。", all, reply, null);
            sent = true;
        } finally {
            if (!sent) {
                Files.deleteIfExists(file.toPath());
                Files.deleteIfExists(folder.toPath());
            }
        }
    }

    void receiveJob(ChatService.ReceiveRequest request, ChatService.Throwing job, Runnable finished) {
        String key = ChatService.fileKey(request.peer.id(), request.packet, request.file.id, false);
        LanNode.Transfer task = new LanNode.Transfer();
        request.task = task;
        service.activeReceives.put(key, request);
        service.diagnostics.record(Diagnostics.Event.TaskStarted);
        Runnable complete = () -> {
            try { finished.run(); }
            finally {
                service.activeReceives.remove(key, request);
                if (!service.stopped) {
                    service.drainReceives();
                    service.changed();
                    service.retryAfterTask();
                }
            }
        };
        try {
            service.receiveWorker.execute(() -> {
                try {
                    ChatService.checkTransfer(task);
                    job.run(task);
                } catch (Exception error) {
                    service.diagnostics.record(Diagnostics.Event.TaskFailed);
                    if (!task.isCancelled()) service.fail(error);
                } finally {
                    service.main.post(() -> {
                        // 结束回调排在本任务已提交的进度之后，释放并发槽时卡片已经收到最终结果。
                        if (progressWrites.containsKey(key) && service.queue(() -> service.main.post(complete))) return;
                        complete.run();
                    });
                }
            });
        } catch (RejectedExecutionException error) {
            service.activeReceives.remove(key, request);
            finished.run();
            if (!service.stopped) service.showError("接收服务已停止");
        }
    }

    private long noticeGeneration;
    private String progressPeer = "";

    synchronized long dismissOutcome() {
        service.transferOutcome = "";
        return ++noticeGeneration;
    }

    synchronized void completeOutcome(long generation, String peer, String result) {
        if (noticeGeneration == generation && (service.activePeer.isEmpty() || peer.equals(service.activePeer))) {
            service.transferOutcome = result;
        }
    }

    boolean progressVisible() {
        return service.activePeer.isEmpty() || service.activePeer.equals(progressPeer);
    }

    boolean transferJob(
            ChatService.Throwing job, Runnable finished, String completion, String cancellation,
            boolean allowQueue, SendPreparationQueue.Preparation preparation) {
        AtomicBoolean finishedOnce = new AtomicBoolean();
        Runnable cleanup = () -> {
            if (finishedOnce.compareAndSet(false, true)) {
                try {
                    finished.run();
                } catch (RuntimeException error) {
                    service.fail(error);
                }
            }
        };
        if (service.stopped || service.disconnecting) {
            cleanup.run();
            service.showError("文件服务已停止，请重新连接");
            return false;
        }
        if (preparation != null && !service.preparations.recovery.ready(preparation)) {
            return service.preparations.enqueue(
                    () -> transferJob(job, cleanup, completion, cancellation, allowQueue, preparation),
                    cleanup, preparation);
        }
        if (!service.busy.compareAndSet(false, true)) {
            // 输入法授权需及时释放，删除/清理也不能延后影响后来收到的文件。
            if (!allowQueue) {
                cleanup.run();
                service.showError("已有文件任务，请等待或取消");
                return false;
            }
            if (preparation != null) preparation.state = "已排队 · 尚未发送";
            return service.preparations.enqueue(
                    () -> transferJob(job, cleanup, completion, cancellation, true, preparation),
                    cleanup,
                    preparation);
        }
        AtomicBoolean claimed = new AtomicBoolean();
        service.transferCleanup = () -> {
            if (claimed.compareAndSet(false, true)) cleanup.run();
        };
        String owner = preparation == null ? service.activePeer : preparation.peer;
        progressPeer = owner;
        long notice = dismissOutcome();
        long epoch = service.transferEpoch.incrementAndGet();
        LanNode.Transfer task = new LanNode.Transfer();
        service.transfer = task;
        service.transferStatus = "准备文件…";
        service.diagnostics.record(Diagnostics.Event.TaskStarted);
        service.changed();
        if (preparation != null) {
            service.preparations.recovery.begin(preparation);
            if (preparation.trusted) task.requireTrustedPeer();
            task.expectTransport(preparation.epoch);
            preparation.task = task;
            if (preparation.canceled) task.close();
        }
        task.preparation = new LanNode.Progress() {
            private String stage = "正在准备";
            @Override public void stage(String value) { stage = value; }
            @Override public void update(int percent) { update(percent, 0); }
            @Override public void update(int percent, double speed) {
                String suffix = speed > 0
                        ? " · " + String.format(Locale.ROOT, "%.1f MiB/s", speed / 1048576.0)
                        : "";
                String label = stage + " " + percent + "%" + suffix;
                service.main.post(() -> {
                    if (!service.stopped && service.transfer == task && !task.isCancelled()) {
                        service.transferStatus = label;
                        if (preparation != null) preparation.state = label;
                        service.changed();
                    }
                });
            }
        };
        try {
            service.transferWorker.execute(() -> {
                if (!claimed.compareAndSet(false, true)) return;
                String result = completion;
                boolean deferred = false;
                try {
                    ChatService.checkTransfer(task);
                    if (preparation != null) service.preparations.validate(preparation);
                    service.preparations.drafts.committing.set(preparation);
                    try {
                        job.run(task);
                    } finally {
                        service.preparations.drafts.committing.remove();
                    }
                    service.diagnostics.record(Diagnostics.Event.TaskCompleted);
                } catch (Exception error) {
                    if (preparation != null && error instanceof SecurityException) {
                        error = new IOException("临时授权已失效，请重新选择文件或文件夹", error);
                    } else if (preparation != null && error instanceof FileNotFoundException) {
                        error = new IOException("原文件不可用，请重新选择", error);
                    }
                    deferred = service.preparations.recovery.defer(preparation, error);
                    if (!deferred && preparation != null && !task.isCancelled() && !preparation.canceled) {
                        preparation.failure = error.getMessage();
                    }
                    if (deferred) {
                        result = preparation.state;
                    } else {
                        result = completion.isEmpty() && cancellation.isEmpty()
                                ? ""
                                : task.isCancelled() ? cancellation : "文件任务失败：" + error.getMessage();
                        if (!task.isCancelled() && preparation != null && preparation.submitted > 0) {
                            result += "；已发邀请保留，请重新选择剩余文件";
                        }
                        service.diagnostics.record(task.isCancelled()
                                ? Diagnostics.Event.TaskCancelled
                                : Diagnostics.Event.TaskFailed);
                        if (!task.isCancelled()) service.fail(error);
                    }
                } finally {
                    if (!deferred) cleanup.run();
                    service.transferCleanup = null;
                    if (preparation != null) preparation.task = null;
                    String outcome = result;
                    boolean resume = deferred;
                    completeOutcome(notice, owner, resume ? "" : outcome);
                    service.transfer = null;
                    service.busy.set(false);
                    service.main.post(() -> {
                        // 新任务可能抢先占用空槽；旧批次仍要回队，但不能覆盖新任务的进度。
                        if (resume) {
                            if (preparation.canceled || service.stopped || service.disconnecting
                                    || service.node != preparation.node) cleanup.run();
                            else {
                                service.preparations.recovery.backoff(preparation);
                                service.preparations.enqueue(
                                    () -> transferJob(job, cleanup, completion, cancellation, allowQueue, preparation),
                                    cleanup, preparation);
                            }
                        }
                        if (!service.stopped && service.transferEpoch.get() == epoch) {
                            service.transferStatus = service.transferOutcome;
                            service.changed();
                            if (!service.preparations.startNext()) service.drainReceives();
                        } else if (resume && !service.stopped && !service.disconnecting) {
                            service.preparations.startNext();
                        }
                    });
                }
            });
            return true;
        } catch (RejectedExecutionException error) {
            cleanup.run();
            service.transferCleanup = null;
            service.transfer = null;
            service.busy.set(false);
            if (!service.stopped) service.showError("文件服务已停止，请重新连接");
            return false;
        }
    }

    void copy(
            InputStream input, OutputStream output, LanNode.Transfer task,
            long limit, String limitError, Consumer<Long> progress) throws IOException {
        if (input == null) throw new IOException("无法读取所选文件");
        byte[] buffer = new byte[65536];
        long total = 0;
        int count;
        task.attachInput(input);
        try {
            long last = System.nanoTime();
            if (progress != null) progress.accept(0L);
            while (true) {
                ChatService.checkTransfer(task);
                count = input.read(buffer);
                ChatService.checkTransfer(task);
                if (count == -1) break;
                if (count > limit - total) throw new IOException(limitError);
                total += count;
                output.write(buffer, 0, count);
                if (progress != null && System.nanoTime() - last >= TimeUnit.MILLISECONDS.toNanos(100)) {
                    progress.accept(total);
                    last = System.nanoTime();
                }
            }
            if (progress != null) progress.accept(total);
        } finally {
            task.detachInput(input);
        }
    }

    void chatPage(
            String peer, LanNode.Message anchor, BooleanSupplier current,
            Consumer<ChatService.ChatPage> result, Consumer<String> error) {
        historyQueries.chatPage(peer, anchor, current, result, error);
    }

    void searchHistory(
            String peer, String query, int number, ChatStore.HistoryIndex index,
            BooleanSupplier current, Consumer<ChatStore.HistoryPage> result,
            Consumer<String> error, int category) {
        historyQueries.searchHistory(peer, query, number, index, current, result, error, category);
    }

    void browseHistory(
            String peer, int category, int page, BooleanSupplier current,
            Consumer<ChatService.BrowsePage> ready, Consumer<String> error, String query) {
        historyQueries.browseHistory(peer, category, page, current, ready, error, query);
    }

    void searchGlobal(
            String query, BooleanSupplier current,
            Consumer<List<ChatStore.GlobalMatch>> ready, Consumer<String> error) {
        historyQueries.searchGlobal(query, current, ready, error);
    }
}
