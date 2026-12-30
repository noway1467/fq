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
import java.util.function.Function;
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
    private static final int RETRY_PAGE_SIZE = 64;
    private final Map<String, FileTaskIndex.RetryCursor> peerReceiveCursors = new HashMap<>();
    private final Map<String, ChatStore.OutgoingCursor> peerSendCursors = new HashMap<>();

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
            clearCursors();
            service.queue(() -> stopWaitingTexts(null, LanNode.Message.STOPPED_TEXT));
        }
        if (enabled && !autoRetryEnabled) {
            networkRecoveryEpoch.incrementAndGet();
            clearCursors();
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
        clearCursors();
        synchronized (service.autoRetriedReceives) {
            service.autoRetriedReceives.clear();
        }
        synchronized (service.autoRetriedSends) {
            service.autoRetriedSends.clear();
        }
    }

    private void clearCursors() {
        synchronized (peerReceiveCursors) {
            peerReceiveCursors.clear();
        }
        synchronized (peerSendCursors) {
            peerSendCursors.clear();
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
            int pendingLimit = SendFiles.limit(
                    service.getSharedPreferences("settings", ChatService.MODE_PRIVATE),
                    "pending_file_limit",
                    10000);
            int concurrency = Math.max(1, service.concurrentReceiveLimit());
            int receiveBudget = Math.max(1, Math.min(pendingLimit, Math.max(8, concurrency * 4)));
            boolean deferred = false;
            for (LanNode.Peer peer : peers.values()) {
                if (!scanValid(connection, current, transport, recovery) || !peer.online) break;
                if (receiveBudget <= 0) {
                    deferred = true;
                    break;
                }
                String token = recovery + ":" + generations.getOrDefault(peer.id(), 0L);
                receiveBudget = scanReceivePages(
                        reader, connection, current, transport, recovery, peer, automatic, token, receiveBudget);
                if (receiveBudget <= 0) deferred = true;
            }
            for (LanNode.Peer peer : peers.values()) {
                if (!scanValid(connection, current, transport, recovery) || !peer.online) break;
                if (current.pendingMessageCount() + service.retrying.size() >= 64) {
                    deferred = true;
                    break;
                }
                String token = recovery + ":" + generations.getOrDefault(peer.id(), 0L);
                if (scanSendPages(reader, connection, current, transport, recovery, peer, token)) {
                    deferred = true;
                }
            }
            if (deferred) retryAfterTask();
        } catch (RuntimeException error) {
            if (!service.stopped) service.fail(error);
        } finally {
            autoRetryQueued.set(false);
            if (autoRetryAgain.getAndSet(false)) retryAfterTask();
        }
    }

    private boolean scanValid(long connection, LanNode current, int transport, long recovery) {
        return service.currentConnection(connection)
                && service.node == current
                && transport == current.transportEpoch()
                && recovery == networkRecoveryEpoch.get()
                && service.storage.autoRetry();
    }

    private int scanReceivePages(
            ChatStore reader,
            long connection,
            LanNode current,
            int transport,
            long recovery,
            LanNode.Peer peer,
            boolean automatic,
            String token,
            int budget) {
        FileTaskIndex.RetryCursor startCursor;
        synchronized (peerReceiveCursors) {
            startCursor = peerReceiveCursors.get(peer.id());
        }
        FileTaskIndex.RetryCursor cursor = startCursor;
        boolean wrapped = cursor == null;
        while (budget > 0 && scanValid(connection, current, transport, recovery) && peer.online) {
            List<ChatStore.FileTask> page = reader.taskIndex.retryPage(peer.id(), automatic, cursor, RETRY_PAGE_SIZE);
            if (page.isEmpty()) {
                if (!wrapped) {
                    cursor = null;
                    wrapped = true;
                    synchronized (peerReceiveCursors) { peerReceiveCursors.remove(peer.id()); }
                    continue;
                }
                synchronized (peerReceiveCursors) { peerReceiveCursors.remove(peer.id()); }
                break;
            }
            boolean hitStart = false;
            boolean exhaustedBudget = false;
            for (ChatStore.FileTask task : page) {
                if (!scanValid(connection, current, transport, recovery) || !peer.online) break;
                if (wrapped && startCursor != null && startCursor.compareTo(task) < 0) {
                    hitStart = true;
                    break;
                }
                cursor = new FileTaskIndex.RetryCursor(task.message.time, task.messageId, task.ordinal);
                if (task.message.outgoing || !SecureIdentity.validFingerprint(task.file.sha256)) continue;
                String key = ChatService.fileKey(task.peer, task.message.number, task.file.id, false);
                if (service.activeReceives.containsKey(key)) continue;
                if (!autoRetryReady(service.autoRetriedReceives, key, token)) continue;
                File target = service.receivedFile(peer, task.message.number, task.file);
                if (service.storage.exists(target) || service.storage.saved(target) != null) continue;
                ReceiveRetry policy = task.retryPolicy();
                service.main.post(() -> enqueueAutoReceive(
                        connection, current, transport, recovery, peer, task, policy, key, token, target));
                budget--;
                if (budget <= 0) {
                    exhaustedBudget = true;
                    break;
                }
            }
            if (exhaustedBudget) {
                synchronized (peerReceiveCursors) { peerReceiveCursors.put(peer.id(), cursor); }
                break;
            }
            if (hitStart) {
                synchronized (peerReceiveCursors) { peerReceiveCursors.remove(peer.id()); }
                break;
            }
            if (page.size() >= RETRY_PAGE_SIZE) {
                synchronized (peerReceiveCursors) { peerReceiveCursors.put(peer.id(), cursor); }
                continue;
            }
            if (!wrapped) {
                cursor = null;
                wrapped = true;
                synchronized (peerReceiveCursors) { peerReceiveCursors.remove(peer.id()); }
                continue;
            }
            synchronized (peerReceiveCursors) { peerReceiveCursors.remove(peer.id()); }
            break;
        }
        return budget;
    }

    private boolean scanSendPages(
            ChatStore reader,
            long connection,
            LanNode current,
            int transport,
            long recovery,
            LanNode.Peer peer,
            String token) {
        boolean needText = !current.hasPendingText(peer.id());
        boolean needFile = filePreparation.availablePermits() > 0;
        if (!needText && !needFile) return false;
        ChatStore.OutgoingCursor startCursor;
        synchronized (peerSendCursors) {
            startCursor = peerSendCursors.get(peer.id());
        }
        ChatStore.OutgoingCursor cursor = startCursor;
        boolean wrapped = cursor == null;
        List<LanNode.Message> selected = new ArrayList<>(2);
        boolean deferred = false;
        while ((needText || needFile) && scanValid(connection, current, transport, recovery) && peer.online) {
            List<ChatStore.OutgoingCandidate> page =
                    reader.unconfirmedOutgoingPage(peer.id(), cursor, RETRY_PAGE_SIZE, true);
            if (page.isEmpty()) {
                if (!wrapped) {
                    cursor = null;
                    wrapped = true;
                    synchronized (peerSendCursors) { peerSendCursors.remove(peer.id()); }
                    continue;
                }
                synchronized (peerSendCursors) { peerSendCursors.remove(peer.id()); }
                break;
            }
            boolean hitStart = false;
            for (ChatStore.OutgoingCandidate candidate : page) {
                if (wrapped && startCursor != null
                        && startCursor.compareTo(candidate.message.time, candidate.rowId) < 0) {
                    hitStart = true;
                    break;
                }
                cursor = new ChatStore.OutgoingCursor(candidate.message.time, candidate.rowId);
                LanNode.Message message = candidate.message;
                String key = peer.id() + "/" + message.number;
                if (service.retrying.containsKey(key) || !autoRetryReady(service.autoRetriedSends, key, token)) continue;
                if (message.files.isEmpty()) {
                    if (!needText) continue;
                    if (message.textRecipient != null
                            && !message.textRecipient.equals(peer.deviceId + "/" + peer.fingerprint)) {
                        continue;
                    }
                    selected.add(message);
                    needText = false;
                } else {
                    if (!needFile) continue;
                    selected.add(message);
                    needFile = false;
                }
                if (!needText && !needFile) break;
            }
            if (!needText && !needFile) {
                synchronized (peerSendCursors) { peerSendCursors.put(peer.id(), cursor); }
                deferred = true;
                break;
            }
            if (hitStart) {
                synchronized (peerSendCursors) { peerSendCursors.remove(peer.id()); }
                break;
            }
            if (page.size() >= RETRY_PAGE_SIZE) {
                synchronized (peerSendCursors) { peerSendCursors.put(peer.id(), cursor); }
                continue;
            }
            if (!wrapped) {
                cursor = null;
                wrapped = true;
                synchronized (peerSendCursors) { peerSendCursors.remove(peer.id()); }
                continue;
            }
            synchronized (peerSendCursors) { peerSendCursors.remove(peer.id()); }
            break;
        }
        for (LanNode.Message message : selected) {
            if (!scanValid(connection, current, transport, recovery) || !peer.online) break;
            if (current.pendingMessageCount() + service.retrying.size() >= 64) {
                deferred = true;
                break;
            }
            service.queue(() -> {
                if (!scanValid(connection, current, transport, recovery) || !peer.online) return;
                if (current.pendingMessageCount() + service.retrying.size() >= 64) {
                    retryAfterTask();
                    return;
                }
                LanNode.Message latest = service.store.findMessage(peer.id(), message.number, true);
                String sendKey = peer.id() + "/" + (latest == null ? message.number : latest.number);
                if (latest == null
                        || !Objects.equals(latest.state, message.state)
                        || SendRetry.of(latest) != SendRetry.of(message)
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
        return deferred;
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
        service.receives.clearPause(peer, task.message.number, task.file.id);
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
                service.failWithLabel(retryLabel(original, null), error);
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
            } else if (saved != null && "对方已校验保存".equals(saved.state)) {
                record.savedFileIds.add(file.id);
            }
        }
        String key = peer.id() + "/" + record.number;
        // 同号重试可以在旧线程返回前重新排队，只有本轮持有者能提交和释放标记。
        Object attempt = new Object();
        if (service.retrying.putIfAbsent(key, attempt) != null) {
            if (done != null) service.main.post(() -> done.accept(false));
            return;
        }
        boolean autoFile = done == null && !record.files.isEmpty();
        if (autoFile && !filePreparation.tryAcquire()) {
            service.retrying.remove(key, attempt);
            return;
        }
        try {
            (record.files.isEmpty() ? service.textRetries : service.retries).execute(() -> {
                boolean success = false;
                Exception failure = null;
                try {
                    if (!valid.getAsBoolean() || service.retrying.get(key) != attempt) {
                        throw new IOException("消息或网络已变化，未重发");
                    }
                    current.retryMessage(
                            peer,
                            record,
                            transport,
                            trusted,
                            () -> valid.getAsBoolean() && service.retrying.get(key) == attempt);
                    success = true;
                } catch (Exception error) {
                    failure = error;
                }
                boolean result = success;
                Exception error = failure;
                if (autoFile) filePreparation.release();
                service.queue(() -> {
                    boolean owned = service.retrying.remove(key, attempt);
                    if (owned && error instanceof LanNode.SourceChangedException) {
                        markRetrySourceChanged(peer.id(), record, (LanNode.SourceChangedException) error, done != null);
                    } else if (owned && error != null) {
                        if (done != null) service.failWithLabel(retryLabel(record, null), error);
                        else service.diagnostics.record(Diagnostics.Event.TaskFailed);
                    }
                    retryAfterTask();
                    if (done != null) service.main.post(() -> done.accept(owned && result));
                });
            });
        } catch (RejectedExecutionException closed) {
            if (autoFile) filePreparation.release();
            service.retrying.remove(key, attempt);
            if (done != null) service.main.post(() -> done.accept(false));
        }
    }

    private static String retryLabel(LanNode.Message record, int[] changedFileIds) {
        if (record == null || record.files == null || record.files.isEmpty()) return null;
        List<String> names = new ArrayList<>();
        if (changedFileIds != null && changedFileIds.length > 0) {
            Set<Integer> changed = new HashSet<>();
            for (int id : changedFileIds) changed.add(id);
            for (Protocol.Attachment file : record.files) {
                if (changed.contains(file.id) && file.name != null && !file.name.isEmpty()) names.add(file.name);
            }
        }
        if (names.isEmpty()) {
            for (Protocol.Attachment file : record.files) {
                if (file.name != null && !file.name.isEmpty()) names.add(file.name);
            }
        }
        if (names.isEmpty()) return null;
        return names.size() == 1 ? names.get(0) : I18n.tf("{0} 等 {1} 个文件", names.get(0), names.size());
    }

    private void markRetrySourceChanged(String peerId, LanNode.Message record,
                                        LanNode.SourceChangedException changed, boolean manual) {
        try {
            if (!stopOutgoingRetry(peerId, record.number, changed.fileIds)) return;
        } catch (IOException | RuntimeException error) {
            service.diagnostics.record(Diagnostics.Event.TaskFailed);
            if (manual) service.failWithLabel(retryLabel(record, changed.fileIds), error);
            return;
        }
        if (manual) service.failWithLabel(retryLabel(record, changed.fileIds), changed);
    }

    boolean stopOutgoingRetry(String peer, long packet, int[] changedIds) throws IOException {
        String key = peer + "/" + packet;
        List<ChatStore.TransferState> written = new ArrayList<>();
        Function<Map<Integer, String>, Set<Integer>> commit = confirmed -> {
            ChatStore.OutgoingStopCommit result = service.store.commitOutgoingStop(peer, packet, changedIds, confirmed);
            if (!result.committed) return null;
            service.retrying.remove(key);
            written.addAll(result.written);
            return result.changed;
        };
        LanNode current = service.node;
        if (current != null) {
            if (!current.commitStoppedRetry(peer, packet, commit)) return false;
        } else {
            if (commit.apply(Collections.emptyMap()) == null) return false;
            try {
                LanNode.cancelStoredOffers(new File(service.getFilesDir(), "security"), peer, packet);
            } catch (IOException | SecurityException error) {
                // SQLite 已提交，启动监听前还会按数据库终态核对残留的旧邀请。
                service.fail(error);
            }
        }
        synchronized (service.autoRetriedSends) {
            service.autoRetriedSends.remove(key);
        }
        service.main.post(() -> {
            if (service.stopped) return;
            for (ChatStore.TransferState state : written) {
                service.replayProgress.remove(state.key);
                service.transfers.restoreProgress(state);
            }
        });
        service.publish();
        return true;
    }

    synchronized void close() {
        closed = true;
        cancelDelay();
    }
}
