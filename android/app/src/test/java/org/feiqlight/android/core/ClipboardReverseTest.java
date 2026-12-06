package org.feiqlight.android.core;

import java.io.*;
import java.net.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.TestPorts;
import org.junit.Test;
import static org.junit.Assert.*;

public final class ClipboardReverseTest {
    private static final byte[] PNG = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aJwAAAABJRU5ErkJggg==");
    private static final LanNode.Listener QUIET = new LanNode.Listener() {
        public void peersChanged() { }
        public void error(String value) { }
        public void message(LanNode.Peer peer, LanNode.Message message, boolean update) { }
    };

    private static void waitFor(BooleanSupplier done) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!done.getAsBoolean() && System.nanoTime() < end) Thread.sleep(10);
        assertTrue(done.getAsBoolean());
    }

    @Test public void blockedDirectTextAndImageUseAuthenticatedReverseConnection() throws Exception {
        File root = Files.createTempDirectory("clipboard-reverse").toFile();
        AtomicInteger connections = new AtomicInteger();
        List<Object> received = new CopyOnWriteArrayList<>();
        try (LanNode local = new LanNode(TestPorts.chat(), true, "a", "test", "手机", "", QUIET);
             LanNode remote = new LanNode(TestPorts.chat(), true, "b", "test", "电脑", "", QUIET)) {
            local.setDeviceId("1".repeat(32));
            remote.setDeviceId("2".repeat(32));
            local.configureSecurity(new File(root, "a"), (name, code) -> true);
            remote.configureSecurity(new File(root, "b"), (name, code) -> true);
            local.start();
            remote.start();
            local.probe(LanNode.endpoint("127.0.0.1:" + remote.port()));
            waitFor(() -> local.peers().size() == 1 && remote.peers().size() == 1);
            LanNode.Peer peer = local.peers().get(0);
            local.verifyPeer(peer);
            remote.allowClipboardPush = true;
            remote.clipboardReceiver = new LanClipboard.Receiver() {
                public String receive(LanNode.Peer sender, String text, BooleanSupplier authorized) {
                    assertTrue(authorized.getAsBoolean());
                    received.add(text);
                    return "OK";
                }
                public String receiveImage(LanNode.Peer sender, byte[] png, BooleanSupplier authorized) {
                    assertTrue(authorized.getAsBoolean());
                    received.add(png);
                    return "OK";
                }
            };
            local.peerConnector = (socket, target) -> {
                connections.incrementAndGet();
                throw new ConnectException("测试单向连接阻断");
            };
            assertEquals("OK", LanClipboard.push(local, peer, "中文 English 😀"));
            assertEquals("OK", LanClipboard.pushImage(local, peer, PNG, () -> true));
            assertEquals("剪贴板未使用支持回连的拨号入口", 2, connections.get());
            assertEquals(2, received.size());
            assertEquals("中文 English 😀", received.get(0));
            assertArrayEquals(PNG, (byte[]) received.get(1));
            waitFor(() -> { synchronized (local.gate) { return local.reverseRequests.isEmpty(); } });
        }
    }

    @Test public void canceledDialReleasesConnectionWithoutSendingClipboard() throws Exception {
        File root = Files.createTempDirectory("clipboard-cancel").toFile();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        AtomicBoolean current = new AtomicBoolean(true);
        CountDownLatch entered = new CountDownLatch(1);
        try (LanNode local = new LanNode(TestPorts.chat(), true, "a", "test", "手机", "", QUIET)) {
            local.setDeviceId("1".repeat(32));
            local.configureSecurity(root, (name, code) -> true);
            local.start();
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + TestPorts.chat()),
                    "offline", "test", "离线联系人", "");
            peer.deviceId = "2".repeat(32);
            peer.fingerprint = "b".repeat(64);
            local.security().ensureTrusted(peer.deviceId, peer.fingerprint, peer.name);
            local.peerConnector = (socket, target) -> {
                entered.countDown();
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!socket.isClosed() && System.nanoTime() < end) {
                    try { Thread.sleep(10); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
                }
                if (!socket.isClosed()) throw new AssertionError("取消没有关闭拨号");
                throw new IOException("连接已取消");
            };
            Future<?> sending = worker.submit(() -> {
                assertThrows(IOException.class, () -> LanClipboard.push(local, peer, "过期内容", current::get));
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            current.set(false);
            sending.get(2, TimeUnit.SECONDS);
            synchronized (local.gate) {
                assertTrue(local.connections.isEmpty());
                assertTrue(local.reverseRequests.isEmpty());
                assertEquals(0, local.controlActive);
            }
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(3, TimeUnit.SECONDS));
        }
    }

    @Test public void trustedVerificationCannotRePairAfterTrustWasRevoked() throws Exception {
        File root = Files.createTempDirectory("verify-revoked").toFile();
        AtomicInteger confirmations = new AtomicInteger();
        try (LanNode local = new LanNode(TestPorts.chat(), true, "a", "test", "手机", "", QUIET);
             LanNode remote = new LanNode(TestPorts.chat(), true, "b", "test", "电脑", "", QUIET)) {
            TlsFilePeer.enable(remote);
            remote.setDeviceId("2".repeat(32));
            local.setDeviceId("1".repeat(32));
            local.configureSecurity(root, (name, code) -> { confirmations.incrementAndGet(); return true; });
            local.start();
            remote.start();
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + remote.port()),
                    "b", "test", "电脑", "");
            peer.deviceId = "2".repeat(32);
            peer.fingerprint = remote.security().fingerprint;
            remote.security().ensureTrusted("1".repeat(32), local.security().fingerprint, "手机");
            local.security().ensureTrusted(peer.deviceId, peer.fingerprint, peer.name);
            local.forgetSecurity(peer);
            confirmations.set(0);
            LanNode.Transfer task = new LanNode.Transfer();
            task.requireTrustedPeer();
            assertThrows(SecureIdentity.TrustException.class, () -> local.verifyPeer(peer, task));
            assertEquals("自动恢复重新发起了配对", 0, confirmations.get());
            assertFalse(local.isPeerTrusted(peer));
        }
    }
}
