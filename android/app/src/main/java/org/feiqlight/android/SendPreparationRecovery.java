package org.feiqlight.android;

import android.os.SystemClock;
import java.io.IOException;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.SecureIdentity;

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
            schedule();
        };
    }

    boolean allowed(SendPreparationQueue.Preparation item) {
        return item.recoverable && item.trusted && !item.canceled && item.submitted == 0
                && !service.stopped && !service.disconnecting && service.storage.autoRetry()
                && item.node != null && service.node == item.node && item.node.isPeerTrusted(item.target);
    }

    boolean ready(SendPreparationQueue.Preparation item) {
        if (!allowed(item)) return true;
        LanNode.Peer live = item.node.peers().stream()
                .filter(peer -> item.target.deviceId.equals(peer.deviceId)
                        && item.target.fingerprint.equals(peer.fingerprint) && peer.online)
                .findFirst().orElse(null);
        boolean online = item.node.networkAvailable() && live != null;
        int epoch = item.node.transportEpoch();
        if (epoch != item.attemptEpoch || online && !item.lastOnline) {
            item.attemptEpoch = epoch;
            item.attempts = 0;
            item.nextAttempt = 0;
        }
        item.lastOnline = online;
        if (!online || item.attempts >= 4 || SystemClock.elapsedRealtime() < item.nextAttempt) {
            item.waiting = true;
            item.state = item.attempts >= 4
                    ? "等待再次上线重试"
                    : "等待上线自动发送";
            schedule();
            return false;
        }
        // 地址允许更新，目标 ID 与证书始终使用用户选择时的快照。
        item.target.endpoint = live.endpoint;
        item.target.login = live.login;
        item.epoch = epoch;
        return true;
    }

    void begin(SendPreparationQueue.Preparation item) {
        item.waiting = false;
        item.verifying = false;
        if (allowed(item)) item.attempts++;
    }

    boolean defer(SendPreparationQueue.Preparation item, Exception error) {
        if (item == null || !allowed(item) || !(error instanceof IOException)
                || error instanceof SecureIdentity.TrustException
                || !item.verifying && item.epoch == item.node.transportEpoch()) {
            return false;
        }
        if (item.task != null && item.task.isCancelled()) return false;
        item.waiting = true;
        item.nextAttempt = SystemClock.elapsedRealtime()
                + (item.attempts <= 1 ? 2000 : item.attempts == 2 ? 5000 : 15000);
        item.state = "等待上线自动发送";
        return true;
    }

    void schedule() {
        if (scheduled || service.stopped || service.disconnecting
                || queue.preparing.stream().noneMatch(item -> item.waiting && !item.canceled)) return;
        scheduled = true;
        service.main.postDelayed(wake, 2000);
    }

    void close() {
        service.main.removeCallbacks(wake);
        scheduled = false;
    }
}
