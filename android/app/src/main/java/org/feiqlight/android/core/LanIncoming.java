package org.feiqlight.android.core;

import java.io.IOException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** 入站消息只在业务提交成功后登记去重；回调不占用网络状态锁。 */
final class LanIncoming {
    private final LanNode node;
    private final Map<String, Long> seen = new LinkedHashMap<>();
    private final HashSet<String> receiving = new HashSet<>();

    LanIncoming(LanNode node) { this.node = node; }

    void deliver(LanNode.Peer peer, Protocol.Packet packet) throws IOException {
        String key = peer.id() + ":" + packet.number;
        synchronized (this) {
            if (seen.containsKey(key)) return;
            if (!receiving.add(key)) throw new IOException("消息正在保存，请稍后重试");
        }
        try {
            node.listener.message(peer, message(peer, packet), false);
            synchronized (this) {
                if (seen.size() >= 8192) seen.remove(seen.keySet().iterator().next());
                seen.put(key, System.nanoTime());
            }
        } finally {
            synchronized (this) { receiving.remove(key); }
        }
    }

    private LanNode.Message message(LanNode.Peer peer, Protocol.Packet packet) {
        LanNode.Message message = new LanNode.Message();
        message.number = packet.number;
        message.time = System.currentTimeMillis();
        message.text = packet.body;
        message.state = "已收到";
        if (packet.replyPacket > 0 && (Objects.equals(packet.replyDeviceId, node.deviceId)
                || Objects.equals(packet.replyDeviceId, peer.deviceId))) {
            message.replyPacket = packet.replyPacket;
            message.replyOutgoing = Objects.equals(packet.replyDeviceId, node.deviceId);
        }
        if ((packet.command & Protocol.FILE) != 0) message.files = Protocol.parseFiles(packet.extra);
        return message;
    }

    synchronized void expire(long now) {
        seen.entrySet().removeIf(entry -> now - entry.getValue() > TimeUnit.MINUTES.toNanos(10));
    }
}
