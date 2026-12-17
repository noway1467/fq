package org.feiqlight.android;

import android.net.Uri;
import java.io.IOException;
import java.net.BindException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import org.feiqlight.android.core.LanNode;

/** 服务拥有所有开放链接与待恢复快照。切网同步切断访问，原网络就绪后串行恢复保存的清单。 */
final class GuestSessions {
    static final class SuspendedShare {
        final String id;
        final String title;
        final int port;
        final long until;
        final String reason;
        final boolean expired;
        final boolean corrupted;

        SuspendedShare(String id, String title, int port, long until, String reason,
                       boolean expired, boolean corrupted) {
            this.id = id;
            this.title = title;
            this.port = port;
            this.until = until;
            this.reason = reason;
            this.expired = expired;
            this.corrupted = corrupted;
        }

        boolean isExpiredAt(long nowMillis) {
            return expired || (until != 0 && until <= nowMillis);
        }

        boolean canRetryAt(long nowMillis) {
            return !corrupted && !isExpiredAt(nowMillis);
        }

        String displayName() {
            return port > 0 ? title + " · 端口 " + port : title;
        }
    }

    private static final class RestoreRun {
        final LanNode node;
        final int epoch;
        final LanNetwork route;
        final LanNode.Transfer task = new LanNode.Transfer();
        final long generation;
        final String singleId;

        RestoreRun(LanNode node, int epoch, LanNetwork route, long generation, String singleId) {
            this.node = node;
            this.epoch = epoch;
            this.route = route;
            this.generation = generation;
            this.singleId = singleId;
        }
    }

    private final ChatService service;
    private final Map<GuestTransfer, GuestLink> opened = new LinkedHashMap<>();
    private final Map<String, SuspendedShare> suspended = new LinkedHashMap<>();
    private final Set<GuestTransfer> pending = new HashSet<>();
    private final Map<String, Integer> idRevisions = new HashMap<>();
    private final Map<String, RestoreRun> singleRuns = new HashMap<>();
    private final List<Runnable> observers = new java.util.concurrent.CopyOnWriteArrayList<>();
    private RestoreRun activeRun;
    private long generation;
    volatile String notice;
    volatile String lastError;
    Runnable beforeMainPublishHook;

    GuestSessions(ChatService service) { this.service = service; }

    void observe(Runnable listener) {
        if (listener != null && !observers.contains(listener)) observers.add(listener);
    }

    void unobserve(Runnable listener) {
        observers.remove(listener);
    }

    private void notifyChanged() {
        service.main.post(() -> {
            service.changed();
            for (Runnable listener : observers) listener.run();
        });
    }

    synchronized boolean isRestoring() { return activeRun != null || !singleRuns.isEmpty(); }

    synchronized boolean isRetrying(String id) {
        return activeRun != null || (id != null && singleRuns.containsKey(id));
    }

    synchronized List<GuestTransfer> active() {
        List<GuestTransfer> result = new ArrayList<>();
        for (GuestTransfer server : opened.keySet()) {
            if (server.active()) result.add(server);
        }
        Collections.reverse(result);
        return result;
    }

    synchronized List<SuspendedShare> suspended() {
        long now = System.currentTimeMillis();
        List<SuspendedShare> result = new ArrayList<>(suspended.size());
        for (SuspendedShare item : suspended.values()) {
            if (!item.expired && item.until != 0 && item.until <= now) {
                result.add(new SuspendedShare(item.id, item.title, item.port, item.until,
                        "分享已到期，请清理记录", true, item.corrupted));
            } else {
                result.add(item);
            }
        }
        return result;
    }

    synchronized boolean contains(GuestTransfer server) {
        return server != null && server.active()
                && (opened.containsKey(server) || service.guestTransfer == server);
    }

    boolean publish(GuestTransfer server, GuestLink link, List<Uri> selection, DocumentGrants.Lease grants) {
        try {
            link.publish(service, selection);
        } catch (IOException failure) {
            lastError = failure.getMessage();
            service.showError(failure.getMessage());
            return false;
        }
        attach(server, link, grants);
        service.guestTransfer = server;
        notifyChanged();
        return true;
    }

    private synchronized void attach(GuestTransfer server, GuestLink link, DocumentGrants.Lease grants) {
        opened.put(server, link);
        suspended.remove(link.id);
        refreshNoticeLocked();
        if (service.guestTransfer == null) service.guestTransfer = server;
        server.received = () -> service.main.post(service::changed);
        server.warning = service::showError;
        server.onClosed(() -> {
            if (grants != null) grants.close();
            service.main.post(() -> onServerClosed(server, link));
        });
    }

    private void onServerClosed(GuestTransfer server, GuestLink link) {
        synchronized (this) {
            // 暂停时已经摘下旧实例，迟到的清理回调不能撤销恢复后的同一链接。
            if (opened.get(server) != link) return;
            opened.remove(server);
            if (service.guestTransfer == server) {
                List<GuestTransfer> remaining = active();
                service.guestTransfer = remaining.isEmpty() ? null : remaining.get(0);
            }
        }
        try {
            link.revoke(service);
            synchronized (this) {
                bumpIdRevisionLocked(link.id);
                suspended.remove(link.id);
                refreshNoticeLocked();
            }
        } catch (IOException failure) {
            synchronized (this) {
                suspended.put(link.id, new SuspendedShare(link.id, link.title(), link.port, link.until,
                        "分享已到期，清理失败：" + failure.getMessage(), true, false));
                refreshNoticeLocked();
            }
            service.showError(failure.getMessage());
        }
        notifyChanged();
    }

    synchronized boolean end(GuestTransfer server) {
        GuestLink link = opened.get(server);
        if (link != null) {
            try {
                link.revoke(service);
            } catch (IOException failure) {
                lastError = failure.getMessage();
                service.showError(failure.getMessage());
                return false;
            }
            bumpIdRevisionLocked(link.id);
            opened.remove(server);
            suspended.remove(link.id);
            refreshNoticeLocked();
        }
        lastError = null;
        if (service.guestTransfer == server) {
            List<GuestTransfer> remaining = active();
            service.guestTransfer = remaining.isEmpty() ? null : remaining.get(0);
        }
        close(server);
        notifyChanged();
        return true;
    }

    synchronized void endSuspended(String id) throws IOException {
        // 列表刷新和点击可能交错。原记录已经恢复时，沿用开放分享的撤销和关停流程。
        GuestTransfer current = openedServerLocked(id);
        if (current != null) {
            if (!end(current)) throw new IOException(lastError);
            return;
        }
        GuestLink.revokeById(service, id);
        bumpIdRevisionLocked(id);
        suspended.remove(id);
        lastError = null;
        refreshNoticeLocked();
        notifyChanged();
    }

    void close(GuestTransfer server) {
        server.requestStop();
        try {
            service.guestCleanup.execute(() -> {
                server.close();
                if (!server.cleanupError.isEmpty()) service.showError(server.cleanupError);
            });
        } catch (RejectedExecutionException shutdown) {
            server.closeAsync();
        }
    }

    synchronized void requestStop() {
        generation++;
        if (activeRun != null) activeRun.task.close();
        for (RestoreRun run : singleRuns.values()) run.task.close();
        for (GuestTransfer server : opened.keySet()) server.requestStop(GuestTransfer.StopReason.NETWORK);
        for (GuestTransfer server : pending) server.requestStop(GuestTransfer.StopReason.NETWORK);
        if (service.guestTransfer != null && !opened.containsKey(service.guestTransfer)) {
            service.guestTransfer.requestStop(GuestTransfer.StopReason.NETWORK);
        }
    }

    synchronized void suspend() {
        requestStop();
        activeRun = null;
        singleRuns.clear();
        Set<GuestTransfer> previous = new HashSet<>(opened.keySet());
        previous.addAll(pending);
        if (service.guestTransfer != null) previous.add(service.guestTransfer);
        service.guestTransfer = null;
        opened.clear();
        pending.clear();
        for (GuestTransfer server : previous) {
            server.requestStop(GuestTransfer.StopReason.NETWORK);
            close(server);
        }
    }

    void restore() {
        RestoreRun run;
        Set<String> ids;
        Map<String, Integer> startRevisions = new HashMap<>();
        synchronized (this) {
            if (!service.online() || service.stopped || isRestoring()) return;
            ids = new HashSet<>(GuestLink.index(service).getAll().keySet());
            for (GuestLink link : opened.values()) ids.remove(link.id);
            if (ids.isEmpty()) {
                suspended.clear();
                notice = null;
                notifyChanged();
                return;
            }
            LanNode node = service.node;
            if (node == null) return;
            run = new RestoreRun(node, node.transportEpoch(), service.lanNetwork(), ++generation, null);
            activeRun = run;
            for (String id : ids) startRevisions.put(id, idRevisionLocked(id));
            notice = "正在恢复分享…";
        }
        notifyChanged();
        enqueueRun(run, ids, startRevisions);
    }

    void retry(String id) {
        if (id == null) return;
        RestoreRun run;
        Map<String, Integer> startRevisions = new HashMap<>();
        synchronized (this) {
            if (!service.online() || service.stopped || activeRun != null || singleRuns.containsKey(id)) return;
            if (hasOpenedIdLocked(id)) {
                suspended.remove(id);
                refreshNoticeLocked();
                notifyChanged();
                return;
            }
            LanNode node = service.node;
            if (node == null) return;
            run = new RestoreRun(node, node.transportEpoch(), service.lanNetwork(), generation, id);
            singleRuns.put(id, run);
            startRevisions.put(id, idRevisionLocked(id));
        }
        notifyChanged();
        enqueueRun(run, Collections.singleton(id), startRevisions);
    }

    private void enqueueRun(RestoreRun run, Set<String> ids, Map<String, Integer> startRevisions) {
        // 先经 guestCleanup 栅栏等待上一轮已绑定的监听器释放原端口，再入后台任务恢复。
        try {
            service.guestCleanup.execute(() -> {
                if (!isRunCurrent(run)) {
                    finishRun(run, false);
                    return;
                }
                try {
                    service.guestTasks.execute(() -> executeRestore(run, ids, startRevisions));
                } catch (RejectedExecutionException rejected) {
                    finishRun(run, false);
                }
            });
        } catch (RejectedExecutionException rejected) {
            finishRun(run, false);
        }
    }

    private void executeRestore(RestoreRun run, Set<String> ids, Map<String, Integer> startRevisions) {
        try {
            String currentNetworkKey = null;
            IOException networkLookupError = null;
            if (run.route == null) {
                currentNetworkKey = "loopback";
            } else {
                try {
                    currentNetworkKey = run.route.guestNetworkKey();
                } catch (IOException error) {
                    networkLookupError = error;
                }
            }
            for (String id : ids) {
                if (!isRunCurrent(run)) break;
                int expectedRev = startRevisions.getOrDefault(id, 0);
                restoreOne(run, id, expectedRev, currentNetworkKey, networkLookupError);
            }
        } finally {
            finishRun(run, true);
        }
    }

    private void restoreOne(RestoreRun run, String id, int expectedRev,
                            String currentNetworkKey, IOException networkLookupError) {
        synchronized (this) {
            if (!isRunCurrentLocked(run) || idRevisionLocked(id) != expectedRev) return;
            if (hasOpenedIdLocked(id)) {
                suspended.remove(id);
                return;
            }
        }
        if (!GuestLink.index(service).contains(id)) {
            removeSuspendedIfCurrent(run, id, expectedRev);
            return;
        }
        GuestLink link;
        try {
            link = GuestLink.read(service, id);
        } catch (Exception error) {
            String shortId = id.length() > 8 ? id.substring(0, 8) : id;
            putSuspendedIfCurrent(run, id, expectedRev, new SuspendedShare(
                    id, "损坏的分享记录 (" + shortId + ")", 0, 0L,
                    "记录缺失或已损坏，请清理记录", false, true));
            return;
        }
        if (link.until != 0 && link.until <= System.currentTimeMillis()) {
            tryCleanExpired(run, id, expectedRev, link);
            return;
        }
        if (networkLookupError != null || !link.network.equals(currentNetworkKey)) {
            putSuspendedIfCurrent(run, id, expectedRev, new SuspendedShare(
                    id, link.title(), link.port, link.until,
                    "等待原局域网和地址恢复", false, false));
            return;
        }
        GuestTransfer server;
        try {
            server = link.reopen(service, run.route, run.task);
        } catch (BindException busy) {
            putSuspendedIfCurrent(run, id, expectedRev, new SuspendedShare(
                    id, link.title(), link.port, link.until,
                    "原端口 " + link.port + " 被占用，请释放后重试", false, false));
            return;
        } catch (Exception error) {
            if (link.until != 0 && link.until <= System.currentTimeMillis()) {
                tryCleanExpired(run, id, expectedRev, link);
                return;
            }
            String reason = error.getMessage();
            if (reason == null || reason.isEmpty()) reason = "原文件不可读或权限已失效，请重新选择";
            putSuspendedIfCurrent(run, id, expectedRev, new SuspendedShare(
                    id, link.title(), link.port, link.until, reason, false, false));
            return;
        }

        Runnable hook = beforeMainPublishHook;
        if (hook != null) hook.run();

        boolean accepted;
        synchronized (this) {
            accepted = isRunCurrentLocked(run)
                    && idRevisionLocked(id) == expectedRev
                    && GuestLink.index(service).contains(id)
                    && !hasOpenedIdLocked(id)
                    && (link.until == 0 || link.until > System.currentTimeMillis());
            if (accepted) pending.add(server);
        }
        if (!accepted) {
            // 归属已失效，立即在后台线程释放刚绑定的原端口，不等待主线程回调。
            server.close();
            return;
        }
        service.main.post(() -> publishRestoredOnMain(run, id, expectedRev, link, server));
    }

    private void publishRestoredOnMain(RestoreRun run, String id, int expectedRev,
                                       GuestLink link, GuestTransfer server) {
        boolean publish;
        synchronized (this) {
            // 若 suspend() 已从 pending 摘走该实例并负责关闭，直接退出避免重复关闭或复活。
            if (!pending.remove(server)) return;
            publish = isRunCurrentLocked(run)
                    && service.online()
                    && idRevisionLocked(id) == expectedRev
                    && GuestLink.index(service).contains(id)
                    && !hasOpenedIdLocked(id)
                    && (link.until == 0 || link.until > System.currentTimeMillis());
            if (publish) {
                attach(server, link, null);
                server.activateRestored();
            }
        }
        if (!publish) {
            close(server);
            return;
        }
        notifyChanged();
    }

    private void tryCleanExpired(RestoreRun run, String id, int expectedRev, GuestLink link) {
        synchronized (this) {
            if (!isRunCurrentLocked(run) || idRevisionLocked(id) != expectedRev || hasOpenedIdLocked(id)) return;
            try {
                GuestLink.revokeById(service, id);
                bumpIdRevisionLocked(id);
                suspended.remove(id);
            } catch (IOException error) {
                suspended.put(id, new SuspendedShare(id, link.title(), link.port, link.until,
                        "分享已到期，清理失败：" + error.getMessage(), true, false));
            }
        }
    }

    private void putSuspendedIfCurrent(RestoreRun run, String id, int expectedRev, SuspendedShare item) {
        synchronized (this) {
            if (!isRunCurrentLocked(run) || idRevisionLocked(id) != expectedRev) return;
            if (!GuestLink.index(service).contains(id) || hasOpenedIdLocked(id)) return;
            suspended.put(id, item);
        }
    }

    private void removeSuspendedIfCurrent(RestoreRun run, String id, int expectedRev) {
        synchronized (this) {
            if (!isRunCurrentLocked(run) || idRevisionLocked(id) != expectedRev) return;
            suspended.remove(id);
        }
    }

    private void finishRun(RestoreRun run, boolean postToMain) {
        Runnable done = () -> {
            boolean changed = false;
            synchronized (this) {
                run.task.close();
                if (run.singleId == null) {
                    if (activeRun == run) {
                        activeRun = null;
                        pruneStaleSuspendedLocked();
                        refreshNoticeLocked();
                        changed = true;
                    }
                } else {
                    if (singleRuns.get(run.singleId) == run) {
                        singleRuns.remove(run.singleId);
                        pruneStaleSuspendedLocked();
                        refreshNoticeLocked();
                        changed = true;
                    }
                }
            }
            if (changed) notifyChanged();
        };
        if (postToMain) service.main.post(done);
        else done.run();
    }

    private void pruneStaleSuspendedLocked() {
        Set<String> indexed = GuestLink.index(service).getAll().keySet();
        suspended.entrySet().removeIf(entry ->
                !indexed.contains(entry.getKey()) || hasOpenedIdLocked(entry.getKey()));
    }

    private void refreshNoticeLocked() {
        if (activeRun != null) {
            notice = "正在恢复分享…";
            return;
        }
        if (suspended.isEmpty()) {
            notice = null;
            return;
        }
        notice = suspended.values().iterator().next().reason;
    }

    private synchronized boolean isRunCurrent(RestoreRun run) {
        return isRunCurrentLocked(run);
    }

    private boolean isRunCurrentLocked(RestoreRun run) {
        if (service.stopped || run.task.isCancelled() || run.generation != generation) return false;
        if (service.node != run.node || run.node == null || run.node.transportEpoch() != run.epoch) return false;
        if (run.singleId == null) return activeRun == run;
        return singleRuns.get(run.singleId) == run;
    }

    private boolean hasOpenedIdLocked(String id) {
        return openedServerLocked(id) != null;
    }

    private GuestTransfer openedServerLocked(String id) {
        for (Map.Entry<GuestTransfer, GuestLink> entry : opened.entrySet()) {
            if (id.equals(entry.getValue().id)) return entry.getKey();
        }
        return null;
    }

    private int idRevisionLocked(String id) {
        Integer value = idRevisions.get(id);
        return value == null ? 0 : value;
    }

    private void bumpIdRevisionLocked(String id) {
        idRevisions.put(id, idRevisionLocked(id) + 1);
    }
}
