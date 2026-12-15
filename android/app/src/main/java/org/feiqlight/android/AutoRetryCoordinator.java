package org.feiqlight.android;

import android.os.SystemClock;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.feiqlight.android.core.*;
import org.feiqlight.android.ChatService.AutoRetryAttempt;

/** 负责网络与对端上线恢复时的自动重试调度、退避计数与重发提交。 */
final class AutoRetryCoordinator {
    private final ChatService service;
    final AtomicLong networkRecoveryEpoch = new AtomicLong();
    private final Map<String, Long> peerOnlineGeneration = new HashMap<>();
    private Set<String> lastOnlinePeers = new HashSet<>();
    private final AtomicBoolean autoRetryQueued = new AtomicBoolean();
    private final AtomicBoolean autoRetryAgain = new AtomicBoolean();
    private long deadline;
    private Runnable delayedAutoRetry;
    private boolean closed;
    private boolean autoRetryEnabled;
    private boolean automaticReceiveEnabled;
    private final Semaphore filePreparation = new Semaphore(1);

    AutoRetryCoordinator(ChatService service) {
        this.service = service;
    }

    void init(boolean enabled) {
        autoRetryEnabled = enabled;
        automaticReceiveEnabled = service.storage.automatic();
    }

    void onSettingsChanged(boolean enabled) {
        if (!enabled && autoRetryEnabled) {
            cancelDelay();
            networkRecoveryEpoch.incrementAndGet();
            service.queue(() -> stopWaitingTexts(null, LanNode.Message.STOPPED_TEXT));
        }
        if (enabled && !autoRetryEnabled) {
            networkRecoveryEpoch.incrementAndGet();
            service.queue(() -> service.store.stopWaitingTexts(null, LanNode.Message.STOPPED_TEXT));
        }
        boolean automatic = service.storage.automatic();
        if (enabled && (!autoRetryEnabled || automatic && !automaticReceiveEnabled)) scheduleAutoRetry();
        automaticReceiveEnabled = automatic;
        autoRetryEnabled = enabled;
    }

    void stopWaitingTexts(String peer, String state) {
        LanNode node = service.node;
        if (node != null) node.stopQueuedTexts(peer);
        service.store.stopWaitingTexts(peer, state);
        service.publish();
    }

    void onNetworkReset() {
        cancelDelay();
        networkRecoveryEpoch.incrementAndGet();
        synchronized (service.autoRetriedReceives) {
            service.autoRetriedReceives.clear();
        }
        synchronized (service.autoRetriedSends) {
            service.autoRetriedSends.clear();
        }
    }

    void onNetworkRecovered() {
        networkRecoveryEpoch.incrementAndGet();
        scheduleAutoRetry();
    }

    void updateOnlinePeers(Map<String, LanNode.Peer> live) {
        Set<String> onlinePeers = new HashSet<>();
        boolean newOnline = false;
        for (LanNode.Peer peer : live.values()) {
            if (peer.online) {
                onlinePeers.add(peer.id());
                if (!lastOnlinePeers.contains(peer.id())) {
                    peerOnlineGeneration.put(
                            peer.id(), peerOnlineGeneration.getOrDefault(peer.id(), 0L) + 1);
                    newOnline = true;
                }
            }
        }
        lastOnlinePeers = onlinePeers;
        if (newOnline) {
            service.main.post(service::drainReceives);
            scheduleAutoRetry();
        }
    }

    boolean autoRetryReady(LinkedHashMap<String, AutoRetryAttempt> tried, String key, String token) {
        synchronized (tried) {
            AutoRetryAttempt previous = tried.get(key);
            if (previous == null || !token.equals(previous.token)) return true;
            if (previous.count >= ReceiveRetry.MAX_ATTEMPTS) return false;
            long remaining = previous.next - SystemClock.elapsedRealtime();
            if (remaining <= 0) return true;
            scheduleAfter(remaining);
            return false;
        }
    }

    static boolean markAutoRetry(LinkedHashMap<String, AutoRetryAttempt> tried, String key, String token) {
        synchronized (tried) {
            AutoRetryAttempt previous = tried.get(key);
            if (previous != null
                    && token.equals(previous.token)
                    && (previous.count >= ReceiveRetry.MAX_ATTEMPTS || SystemClock.elapsedRealtime() < previous.next)) {
                return false;
            }
            // 一批可超过 4096 项。终态提交和切网才回收计数，避免同一轮无限重试。
            if (previous == null || !token.equals(previous.token)) {
                previous = new AutoRetryAttempt(token);
            }
            previous.count++;
            previous.next = SystemClock.elapsedRealtime() + ReceiveRetry.delayMillis(previous.count);
            tried.put(key, previous);
            return true;
        }
    }

    void retryAfterTask() {
        // 恢复通知与失败落盘没有先后保证；任务释放资源后补扫，并合并密集通知。
        scheduleAfter(ReceiveRetry.delayMillis(1));
    }

    private synchronized void scheduleAfter(long delay) {
        if (closed || service.stopped || !service.storage.autoRetry()) return;
        long next = SystemClock.elapsedRealtime() + delay;
        if (delayedAutoRetry != null && deadline <= next) return;
        if (delayedAutoRetry != null) service.main.removeCallbacks(delayedAutoRetry);
        deadline = next;
        delayedAutoRetry = new Runnable() {
            @Override public void run() {
                synchronized (AutoRetryCoordinator.this) {
                    if (delayedAutoRetry != this) return;
                    delayedAutoRetry = null;
                }
                scheduleAutoRetry();
            }
        };
        if (!service.main.postDelayed(delayedAutoRetry, delay)) delayedAutoRetry = null;
    }

    private synchronized void cancelDelay() {
        if (delayedAutoRetry != null) service.main.removeCallbacks(delayedAutoRetry);
        delayedAutoRetry = null;
        autoRetryAgain.set(false);
    }

    void scheduleAutoRetry() {
        if (service.stopped || !service.storage.autoRetry()) return;
        if (!autoRetryQueued.compareAndSet(false, true)) {
            autoRetryAgain.set(true);
            return;
        }
        long connection = service.connectionEpoch();
        boolean accepted = service.queue(() -> {
            LanNode current = service.node;
            if (!service.currentConnection(connection)
                    || current == null
                    || !current.networkAvailable()
                    || !service.storage.autoRetry()) {
                autoRetryQueued.set(false);
                if (autoRetryAgain.getAndSet(false)) retryAfterTask();
                return;
            }
            long recovery = networkRecoveryEpoch.get();
            int transport = current.transportEpoch();
            Map<String, LanNode.Peer> peers = new HashMap<>();
            for (LanNode.Peer peer : current.peers()) {
                if (peer.online && current.isPeerTrusted(peer)) peers.put(peer.id(), peer);
            }
            Map<String, Long> generations = new HashMap<>(peerOnlineGeneration);
            try {
                service.archive.execute(() -> runAutoRetryScan(
                        connection, current, transport, recovery, peers, generations));
            } catch (RejectedExecutionException closed) {
                autoRetryQueued.set(false);
            }
        });
        if (!accepted) autoRetryQueued.set(false);
    }

    private void runAutoRetryScan(
            long connection,
            LanNode current,
            int transport,
            long recovery,
            Map<String, LanNode.Peer> peers,
            Map<String, Long> generations) {
        try (ChatStore reader = new ChatStore(service)) {
            if (!service.currentConnection(connection)
                    || service.node != current
                    || transport != current.transportEpoch()) {
                return;
            }
            boolean automatic = service.storage.automatic();
            List<ChatStore.FileTask> tasks = new ArrayList<>();
            for (String id : peers.keySet()) tasks.addAll(reader.taskIndex.retry(id, automatic));
            tasks.sort(Comparator.comparingLong(task -> task.message.time));
            for (ChatStore.FileTask task : tasks) {
                LanNode.Peer peer = peers.get(task.peer);
                if (peer == null
                        || task.message.outgoing
                        || !SecureIdentity.validFingerprint(task.file.sha256)) {
                    continue;
                }
                ReceiveRetry policy = task.retryPolicy();
                String token = recovery + ":" + generations.getOrDefault(peer.id(), 0L);
                String key = ChatService.fileKey(task.peer, task.message.number, task.file.id, false);
                if (!autoRetryReady(service.autoRetriedReceives, key, token)) continue;
                File target = service.receivedFile(peer, task.message.number, task.file);
                if (service.storage.exists(target) || service.storage.saved(target) != null) continue;
                service.main.post(() -> enqueueAutoReceive(
                        connection, current, transport, recovery, peer, task, policy, key, token, target));
            }
            for (LanNode.Peer peer : peers.values()) {
                String token = recovery + ":" + generations.getOrDefault(peer.id(), 0L);
                java.util.function.Predicate<LanNode.Message> eligible = candidate -> {
                    String key = peer.id() + "/" + candidate.number;
                    return !service.retrying.contains(key) && autoRetryReady(service.autoRetriedSends, key, token);
                };
                List<LanNode.Message> candidates = new ArrayList<>();
                if (!current.hasPendingText(peer.id())) candidates.addAll(reader.unconfirmedOutgoingMessages(peer.id(), 1,
                        message -> message.files.isEmpty() && (message.textRecipient == null ||
                                message.textRecipient.equals(peer.deviceId + "/" + peer.fingerprint)) && eligible.test(message), true));
                if (filePreparation.availablePermits() > 0) candidates.addAll(reader.unconfirmedOutgoingMessages(peer.id(), 1,
                        message -> !message.files.isEmpty() && eligible.test(message), true));
                for (LanNode.Message message : candidates) {
                    if (!service.currentConnection(connection)
                            || service.node != current
                            || transport != current.transportEpoch()
                            || recovery != networkRecoveryEpoch.get()
                            || !service.storage.autoRetry()
                            || !peer.online) {
                        break;
                    }
                    if (current.pendingMessageCount() + service.retrying.size() >= 64) {
                        retryAfterTask();
                        break;
                    }
                    service.queue(() -> {
                        if (!service.currentConnection(connection)
                                || service.node != current
                                || transport != current.transportEpoch()
                                || recovery != networkRecoveryEpoch.get()
                                || !service.storage.autoRetry()
                                || !peer.online) {
                            return;
                        }
                        if (current.pendingMessageCount() + service.retrying.size() >= 64) {
                            retryAfterTask();
                            return;
                        }
                        LanNode.Message latest = service.store.findMessage(peer.id(), message.number, true);
                        String sendKey = peer.id() + "/" + (latest == null ? message.number : latest.number);
                        if (latest == null
                                || !Objects.equals(latest.state, message.state) || SendRetry.of(latest) != SendRetry.of(message)
                                || (!latest.files.isEmpty() && filePreparation.availablePermits() == 0)
                                || (latest.files.isEmpty() && current.hasPendingText(peer.id()))
                                || !markAutoRetry(service.autoRetriedSends, sendKey, token)) {
                            return;
                        }
                        BooleanSupplier valid = () -> service.currentConnection(connection)
                                && peer.online
                                && recovery == networkRecoveryEpoch.get()
                                && service.storage.autoRetry();
                        submitRetry(peer, latest, current, transport, true, valid, null);
                    });
                }
            }
        } catch (RuntimeException error) {
            if (!service.stopped) service.fail(error);
        } finally {
            autoRetryQueued.set(false);
            if (autoRetryAgain.getAndSet(false)) retryAfterTask();
        }
    }

    private void enqueueAutoReceive(
            long connection,
            LanNode current,
            int transport,
            long recovery,
            LanNode.Peer peer,
            ChatStore.FileTask task,
            ReceiveRetry initialPolicy,
            String key,
            String token,
            File target) {
        if (!service.currentConnection(connection)
                || service.node != current
                || transport != current.transportEpoch()
                || recovery != networkRecoveryEpoch.get()
                || !service.storage.autoRetry()
                || !peer.online
                || !current.isPeerTrusted(peer)
                || service.incomingOfferCanceled(task.peer, task.message.number, task.file.id)
                || service.receivedFileOperations.contains(target)) {
            return;
        }
        ChatService.FileProgress progress = service.progress(
                task.peer, task.message.number, task.file.id, false);
        ReceiveRetry latest = progress == null ? initialPolicy : progress.retryPolicy;
        if (!latest.eligible(service.storage.automatic())) return;
        ChatService.ReceiveRequest pending = service.waiting.get(target.getName());
        if (pending != null && (pending.admission != ReceiveScheduler.Admission.AUTOMATIC
                || latest == ReceiveRetry.INVITATION)) return;
        int limit = SendFiles.limit(
                service.getSharedPreferences("settings", ChatService.MODE_PRIVATE),
                "pending_file_limit",
                10000);
        if (pending == null && service.waiting.size() >= limit) {
            retryAfterTask();
            return;
        }
        if (!markAutoRetry(service.autoRetriedReceives, key, token)) return;
        ChatService.ReceiveRequest request = new ChatService.ReceiveRequest(
                peer, task.message.number, task.file);
        request.autoRetry = true;
        service.waiting.put(target.getName(), request);
        if (latest == ReceiveRetry.INTERRUPTED) {
            request.admission = ReceiveScheduler.Admission.READY;
            int percent = progress != null ? progress.percent : task.savedProgress.percent;
            service.transfers.receiveProgress(task.peer, task.message.number, task.file.id, percent,
                    "排队中", 0, null, ReceiveRetry.ACTIVE);
        }
        service.drainReceives();
    }

    void retryMessage(LanNode.Peer peer, LanNode.Message original, Consumer<Boolean> done) {
        service.queue(() -> {
            try {
                LanNode.Message record = service.store.findMessage(peer.id(), original.number, true);
                if (record == null) throw new IOException("原消息已不存在");
                if (!record.canRetry()) {
                    throw new IOException("此消息已经重发或已送达");
                }
                if (record.textRecipient != null && service.transfers.textOutbox.trusted(peer)) {
                    if (!record.textRecipient.equals(peer.deviceId + "/" + peer.fingerprint)) throw new IOException("原目标设备身份已变化");
                    service.store.changeTextState(peer.id(), record.number, record.state,
                            LanNode.Message.WAITING_TEXT, SendRetry.RETRYABLE);
                    synchronized (service.autoRetriedSends) { service.autoRetriedSends.remove(peer.id() + "/" + record.number); }
                    service.scheduleAutoRetry();
                    service.publish();
                    service.main.post(() -> done.accept(true));
                    return;
                }
                LanNode current = service.requireNode();
                if (LanNode.Message.STOPPED_TEXT.equals(record.state)) {
                    service.store.changeTextState(peer.id(), record.number, record.state, "发送失败", SendRetry.RETRYABLE);
                    SendRetry.RETRYABLE.set(record, "发送失败");
                }
                submitRetry(
                        peer,
                        record,
                        current,
                        current.transportEpoch(),
                        record.textRecipient != null || current.isPeerTrusted(peer),
                        () -> service.node == current && !service.stopped,
                        done);
            } catch (Exception error) {
                service.fail(error);
                service.main.post(() -> done.accept(false));
            }
        });
    }

    void submitRetry(
            LanNode.Peer peer,
            LanNode.Message record,
            LanNode current,
            int transport,
            boolean trusted,
            BooleanSupplier valid,
            Consumer<Boolean> done) {
        Map<String, ChatStore.TransferState> savedStates = record.files.isEmpty()
                ? Collections.emptyMap()
                : service.store.resolveMessageTransfers(peer.id(), Collections.singletonList(record));
        for (Protocol.Attachment file : record.files) {
            ChatStore.TransferState saved = savedStates.get(
                    ChatService.fileKey(peer.id(), record.number, file.id, true));
            if (saved != null && ("已取消发送".equals(saved.state) || "对方已拒绝".equals(saved.state))) {
                record.canceledFileIds.add(file.id);
            }
        }
        String key = peer.id() + "/" + record.number;
        if (!service.retrying.add(key)) {
            if (done != null) service.main.post(() -> done.accept(false));
            return;
        }
        boolean autoFile = done == null && !record.files.isEmpty();
        if (autoFile && !filePreparation.tryAcquire()) {
            service.retrying.remove(key);
            return;
        }
        try {
            (record.files.isEmpty() ? service.textRetries : service.retries).execute(() -> {
                boolean success = false;
                try {
                    if (!valid.getAsBoolean() || !service.retrying.contains(key)) {
                        throw new IOException("消息或网络已变化，未重发");
                    }
                    current.retryMessage(
                            peer,
                            record,
                            transport,
                            trusted,
                            () -> valid.getAsBoolean() && service.retrying.contains(key));
                    success = true;
                } catch (Exception error) {
                    if (done != null) service.fail(error);
                    else service.diagnostics.record(Diagnostics.Event.TaskFailed);
                }
                boolean result = success;
                if (autoFile) filePreparation.release();
                service.queue(() -> {
                    service.retrying.remove(key);
                    retryAfterTask();
                    if (done != null) service.main.post(() -> done.accept(result));
                });
            });
        } catch (RejectedExecutionException closed) {
            if (autoFile) filePreparation.release();
            service.retrying.remove(key);
            if (done != null) service.main.post(() -> done.accept(false));
        }
    }

    synchronized void close() {
        closed = true;
        cancelDelay();
    }
}
