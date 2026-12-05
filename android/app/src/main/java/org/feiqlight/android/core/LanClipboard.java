package org.feiqlight.android.core;

import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import javax.net.ssl.SSLSocket;

public final class LanClipboard {
    public static final int MAX_TEXT_CHARS = 4000;
    public static final int MAX_TEXT_UTF8_BYTES = 12000;
    public static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    public static final int MAX_IMAGE_SIDE = 8192;
    public static final int MAX_IMAGE_PIXELS = 16 * 1024 * 1024;

    private LanClipboard() { }

    public interface Receiver {
        String receive(LanNode.Peer peer, String text, BooleanSupplier authorized);

        default String receiveImage(LanNode.Peer peer, byte[] png, BooleanSupplier authorized) {
            return "REJECTED";
        }
    }

    public static void imageDimensions(long width, long height) throws IOException {
        if (width < 1 || height < 1
                || width > MAX_IMAGE_SIDE || height > MAX_IMAGE_SIDE
                || width * height > MAX_IMAGE_PIXELS) {
            throw new IOException("剪贴板图片尺寸超过限制，请用文件传输");
        }
    }

    public static byte[] image(byte[] png) throws IOException {
        if (png == null || png.length < 45 || png.length > MAX_IMAGE_BYTES) {
            throw new IOException("剪贴板图片须为 PNG，且不超过 8 MiB，请用文件传输");
        }
        byte[] signature = {
            (byte) 137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13, 73, 72, 68, 82
        };
        for (int i = 0; i < signature.length; i++) {
            if (png[i] != signature[i]) {
                throw new IOException("剪贴板图片的 PNG 格式无效");
            }
        }
        long width = Integer.toUnsignedLong(ByteBuffer.wrap(png, 16, 4).getInt());
        long height = Integer.toUnsignedLong(ByteBuffer.wrap(png, 20, 4).getInt());
        imageDimensions(width, height);
        return png;
    }

    public static byte[] encode(String text) throws IOException {
        if (text == null || text.isEmpty() || text.length() > MAX_TEXT_CHARS || text.indexOf(0) >= 0) {
            throw new IOException("剪贴板文字须为 1 至 4000 字，不能包含空字符");
        }
        ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text));
        if (encoded.remaining() > MAX_TEXT_UTF8_BYTES) {
            throw new IOException("剪贴板文字超过 12000 字节，请用文件传输");
        }
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        return bytes;
    }

    static String receive(LanNode node, Protocol.Packet identity, RequestInput input) throws IOException {
        byte[] bytes = SecureIdentity.readFrame(input, 16384);
        LanNode.Peer peer = new LanNode.Peer(
                null, identity.login, identity.host, identity.body, identity.extra);
        peer.deviceId = identity.deviceId;
        peer.fingerprint = identity.fingerprint;
        if (!node.allowClipboardPush && !node.clipboardSyncAllowed.test(peer)) return "DISABLED";
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            encode(text);
        } catch (IOException invalid) {
            return result(identity, "INVALID");
        }
        int epoch = node.transportEpoch();
        BooleanSupplier authorized = () -> !node.closed
                && epoch == node.transportEpoch()
                && (node.allowClipboardPush || node.clipboardSyncAllowed.test(peer))
                && node.security.isTrusted(identity.deviceId, identity.fingerprint);
        Receiver receiver = node.clipboardReceiver;
        if (!authorized.getAsBoolean()) return "REJECTED";
        return result(identity, receiver == null ? "UNAVAILABLE" : receiver.receive(peer, text, authorized));
    }

    static String receiveImage(
            LanNode node, Protocol.Packet identity, RequestInput input, OutputStream output)
            throws IOException {
        LanNode.Peer peer = new LanNode.Peer(
                null, identity.login, identity.host, identity.body, identity.extra);
        peer.deviceId = identity.deviceId;
        peer.fingerprint = identity.fingerprint;
        if (!node.allowClipboardPush && !node.clipboardSyncAllowed.test(peer)) return "DISABLED";
        int epoch = node.transportEpoch();
        BooleanSupplier authorized = () -> !node.closed
                && epoch == node.transportEpoch()
                && (node.allowClipboardPush || node.clipboardSyncAllowed.test(peer))
                && node.security.isTrusted(identity.deviceId, identity.fingerprint);
        Receiver receiver = node.clipboardReceiver;
        if (!authorized.getAsBoolean()) return "REJECTED";
        if (receiver == null) return result(identity, "UNAVAILABLE");
        SecureIdentity.writeText(output, "READY");
        input.begin(15000);
        byte[] png = SecureIdentity.readFrame(input, MAX_IMAGE_BYTES);
        try {
            image(png);
        } catch (IOException invalid) {
            return result(identity, "INVALID");
        }
        input.begin(5000);
        if (!"APPLY".equals(SecureIdentity.readText(input, 32))) return "REJECTED";
        return result(identity, authorized.getAsBoolean() ? receiver.receiveImage(peer, png, authorized) : "REJECTED");
    }

    static String result(Protocol.Packet identity, String value) {
        boolean detailed = "LOCKED".equals(value) || "NOTIFY_DISABLED".equals(value)
                || "INVALID".equals(value) || "UNAVAILABLE".equals(value);
        return detailed && !identity.clipboardReasons ? "REJECTED" : value;
    }

    public static String push(LanNode node, LanNode.Peer peer, String text) throws IOException {
        return push(node, peer, text, () -> true);
    }

    public static String push(
            LanNode node, LanNode.Peer peer, String text, BooleanSupplier current)
            throws IOException {
        byte[] bytes = encode(text);
        if (!node.isPeerTrusted(peer)) throw new IOException("请先与此设备完成配对");
        Socket raw = node.secureConnect(peer.endpoint);
        try (SSLSocket socket = node.sessions.authenticatedClient(raw, peer.fingerprint)) {
            node.sessions.authenticateSecureClient(
                    socket, peer.deviceId, peer.fingerprint, peer.name, true, true);
            if (!current.getAsBoolean()) throw new CancellationException();
            SecureIdentity.writeText(socket.getOutputStream(), "C\n" + node.port);
            SecureIdentity.writeFrame(socket.getOutputStream(), bytes);
            socket.setSoTimeout(6000);
            try {
                return SecureIdentity.readText(socket.getInputStream(), 32);
            } catch (EOFException unsupported) {
                throw new IOException("对方版本不支持剪贴板同步，请更新对方飞Q", unsupported);
            }
        } finally {
            LanNode.closeSocket(raw);
            node.releaseConnection(raw);
        }
    }

    public static String pushImage(
            LanNode node, LanNode.Peer peer, byte[] png, BooleanSupplier current)
            throws IOException {
        image(png);
        if (!node.isPeerTrusted(peer)) throw new IOException("请先与此设备完成配对");
        Socket raw = node.secureConnect(peer.endpoint);
        ScheduledFuture<?> cancellation = null;
        try {
            cancellation = node.timer.scheduleAtFixedRate(
                    () -> {
                        if (!current.getAsBoolean()) LanNode.closeSocket(raw);
                    },
                    0,
                    50,
                    TimeUnit.MILLISECONDS);
            try (SSLSocket socket = node.sessions.authenticatedClient(raw, peer.fingerprint)) {
                Protocol.Packet remote = node.sessions.authenticateSecureClient(
                        socket, peer.deviceId, peer.fingerprint, peer.name, true, true);
                if (!remote.clipboardImages) {
                    throw new IOException("对方版本不支持图片剪贴板同步，请更新对方飞Q");
                }
                if (!node.moveConnection(raw, LanNode.ConnectionClass.DATA)) {
                    throw new LanNode.ConnectionCapacityException();
                }
                if (!current.getAsBoolean()) throw new CancellationException();
                socket.setSoTimeout(15000);
                SecureIdentity.writeText(socket.getOutputStream(), "I\n" + node.port);
                String result = SecureIdentity.readText(socket.getInputStream(), 32);
                if (!"READY".equals(result)) return result;
                if (!current.getAsBoolean()) throw new CancellationException();
                SecureIdentity.writeFrame(socket.getOutputStream(), png, MAX_IMAGE_BYTES);
                if (!current.getAsBoolean()) throw new CancellationException();
                SecureIdentity.writeText(socket.getOutputStream(), "APPLY");
                return SecureIdentity.readText(socket.getInputStream(), 32);
            }
        } catch (EOFException unsupported) {
            throw new IOException("对方版本不支持剪贴板同步，请更新对方飞Q", unsupported);
        } catch (RejectedExecutionException stopped) {
            throw new CancellationException();
        } finally {
            if (cancellation != null) cancellation.cancel(false);
            LanNode.closeSocket(raw);
            node.releaseConnection(raw);
        }
    }
}
