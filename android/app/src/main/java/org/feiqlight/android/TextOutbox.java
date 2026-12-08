package org.feiqlight.android;

import android.os.Build;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.SecureIdentity;

/** 普通文本提交以聊天库事务为界。网络节点可以在持久化之前或之后被重建。 */
final class TextOutbox {
    private static final AtomicLong sequence = new AtomicLong();
    private final ChatService service;

    TextOutbox(ChatService service) { this.service = service; }

    static boolean canStop(LanNode.Message message) {
        return message.textRecipient != null && ("等待确认".equals(message.state) || message.canRetry()
                && !LanNode.Message.STOPPED_TEXT.equals(message.state) && !message.state.contains("身份核对未通过"));
    }

    boolean trusted(LanNode.Peer peer) throws IOException {
        if (!service.storage.autoRetry() || service.stopped) return false;
        LanNode node = service.node;
        SecureIdentity identity = node == null ? AppIdentity.get(service) : node.security();
        return identity != null && identity.isTrusted(peer.deviceId, peer.fingerprint);
    }

    void submit(LanNode.Peer peer, String text, LanNode.Message reply) throws IOException {
        if (!trusted(peer)) throw new IOException("设备信任或自动重试设置已变化，请重新发送");
        if (text.trim().isEmpty() || text.indexOf(0) >= 0 || !StandardCharsets.UTF_8.newEncoder().canEncode(text)
                || MessageText.asFile(text)) throw new IOException("请输入有效的普通文本消息");
        LanNode.Message message = new LanNode.Message();
        message.time = System.currentTimeMillis();
        message.number = sequence.updateAndGet(previous -> Math.max(previous + 1, message.time * 1024));
        message.outgoing = true;
        message.text = text;
        message.state = LanNode.Message.WAITING_TEXT;
        message.textRecipient = peer.deviceId + "/" + peer.fingerprint;
        if (reply != null) {
            message.replyPacket = reply.number;
            message.replyOutgoing = reply.outgoing;
            message.replySender = reply.outgoing ? service.getSharedPreferences("settings", 0).getString("name", Build.MODEL) : peer.name;
            message.replyPreview = ChatService.replySummary(reply);
        }
        if (!service.store.message(peer, message, false, peer.id().equals(service.activePeer)))
            throw new IOException("消息号已使用，请重新提交");
        service.publish();
        service.scheduleAutoRetry();
    }

    boolean selectable(LanNode.Peer peer) {
        try { return trusted(peer); }
        catch (IOException error) { service.fail(error); return false; }
    }
}
