package org.feiqlight.android;

import android.os.SystemClock;
import java.io.IOException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.feiqlight.android.core.LanNode;

/** 只恢复尚未提交的可信设备批次；已提交邀请仍由历史自动重试负责。 */
final class SendPreparationRecovery {
    private final ChatService service;
    private final SendPreparationQueue queue;
    private boolean scheduled;
    private final Runnable wake;

    SendPreparationRecovery(ChatService service, SendPreparationQueue queue) {
        this.service = service;
        this.queue = queue;
        wake = () -> {
            scheduled = false;
            if (!service.stopped && !service.disconnecting) queue.startNext();
        };
    }

    boolean allowed(SendPreparationQueue.Preparation item) {
        return item.phase == SendPreparationQueue.Phase.ACTIVE && item.trusted && !item.canceled && item.submitted < item.items
                && !service.stopped && !service.disconnecting && service.storage.autoRetry()
                && item.node != null && service.node == item.node && item.node.isPeerTrusted(item.target);
    }

    boolean ready(SendPreparationQueue.Preparation item) {
        if (item.phase != SendPreparationQueue.Phase.ACTIVE || item.awaitingContinue) return false;
        if (!allowed(item)) return true;
        int epoch = item.node.transportEpoch();
        boolean online = item.node.refreshSendTarget(item.target, epoch);
        updatePresence(item, online, epoch);
        if (!online || item.attempts >= 4 || SystemClock.elapsedRealtime() < item.nextAttempt) {
            item.waiting = true;
            item.state = item.attempts >= 4
                    ? "等待再次上线重试"
                    : "等待上线自动发送";
            schedule();
            return false;
        }
        // 地址允许更新，目标 ID 与证书始终使用用户选择时的快照。
        item.epoch = epoch;
        return true;
    }

    void begin(SendPreparationQueue.Preparation item) {
        if (allowed(item)) item.attempts++;
    }

    boolean defer(SendPreparationQueue.Preparation item, Exception error) {
        if (item == null || item.canceled || item.task != null && item.task.isCancelled()) return false;
        if (error instanceof LanNode.TransportUnavailableException && allowed(item)) return true;
        if (item.submitted == 0 || item.submitted >= item.items || item.node == null
                || service.node != item.node || !item.node.isPeerTrusted(item.target)) return false;
        item.awaitingContinue = true;
        item.state = "剩余 " + (item.items - item.submitted) + " 个 · " + error.getMessage();
        return true;
    }

    void backoff(SendPreparationQueue.Preparation item) {
        if (item.awaitingContinue) return;
        item.waiting = true;
        if (item.epoch == item.node.transportEpoch() && item.attempts > 0) {
            item.nextAttempt = SystemClock.elapsedRealtime() + (item.attempts == 1 ? 2000 : item.attempts == 2 ? 5000 : 15000);
        }
        item.state = "等待上线自动发送";
    }

    void schedule() {
        close();
        if (service.stopped || service.disconnecting) return;
        long now = SystemClock.elapsedRealtime(), next = Long.MAX_VALUE;
        for (SendPreparationQueue.Preparation item : queue.preparing) {
            if (!item.waiting || !allowed(item) || item.attempts >= 4 || item.nextAttempt <= now ||
                    !item.node.networkAvailable()) continue;
            boolean online = item.node.peers().stream().anyMatch(peer -> peer.online &&
                    item.target.deviceId.equals(peer.deviceId) && item.target.fingerprint.equals(peer.fingerprint));
            if (online) next = Math.min(next, item.nextAttempt);
        }
        if (next == Long.MAX_VALUE) return;
        scheduled = true;
        service.main.postDelayed(wake, Math.max(1, next - now));
    }

    void peersChanged(LanNode node, Map<String, LanNode.Peer> peers) {
        if (node == null) return;
        int epoch = node.transportEpoch();
        Set<String> online = new HashSet<>();
        if (node.networkAvailable()) {
            for (LanNode.Peer peer : peers.values()) {
                if (peer.online) online.add(peer.deviceId + "/" + peer.fingerprint);
            }
        }
        service.main.post(() -> {
            if (service.stopped || service.disconnecting || service.node != node || epoch != node.transportEpoch()) return;
            for (SendPreparationQueue.Preparation item : queue.preparing) {
                if (item.node == node)
                    updatePresence(item, online.contains(item.target.deviceId + "/" + item.target.fingerprint), epoch);
            }
            queue.startNext();
        });
    }

    private static void updatePresence(SendPreparationQueue.Preparation item, boolean online, int epoch) {
        if (epoch != item.attemptEpoch || online && !item.lastOnline) {
            item.attemptEpoch = epoch;
            item.attempts = 0;
            item.nextAttempt = 0;
        }
        item.lastOnline = online;
    }

    void close() {
        service.main.removeCallbacks(wake);
        scheduled = false;
    }
}
