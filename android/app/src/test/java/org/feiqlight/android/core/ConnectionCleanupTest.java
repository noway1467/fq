package org.feiqlight.android.core;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.feiqlight.android.TestPorts;
import org.junit.Test;
import static org.junit.Assert.*;

public final class ConnectionCleanupTest {
    private static final class Inbox implements LanNode.Listener {
        final BlockingQueue<LanNode.Message> messages = new LinkedBlockingQueue<>();
        public void peersChanged() { }
        public void error(String message) { }
        public void message(LanNode.Peer peer, LanNode.Message message, boolean update) {
            if (!message.outgoing && !update) messages.add(message);
        }
    }

    private static LanNode node(File root, String id, Inbox inbox) throws IOException {
        LanNode node = new LanNode(TestPorts.chat(), true, id, "test", id, "", inbox);
        node.setDeviceId(id);
        node.configureSecurity(root, (name, code) -> true);
        node.start();
        return node;
    }

    private static LanNode.Peer peer(LanNode node) throws IOException {
        LanNode.Peer peer = new LanNode.Peer(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), node.port()),
                node.login, node.host, node.nickname, "");
        peer.deviceId = node.deviceId;
        peer.fingerprint = node.security().fingerprint;
        return peer;
    }

    private static void noConnections(LanNode node) {
        synchronized (node.gate) {
            assertTrue(node.connections.isEmpty());
            assertTrue(node.connectionClasses.isEmpty());
            assertTrue(node.connectionFingerprints.isEmpty());
            assertTrue(node.reverseRequests.isEmpty());
            assertEquals(0, node.controlActive);
            assertEquals(0, node.dataActive);
            assertEquals(0, node.toolActive);
        }
    }

    @Test public void physicalBindingRejectsOnlyOwnListeningEndpointBeforeDial() throws Exception {
        InetAddress address = InetAddress.getByName("192.168.42.3");
        try (LanNode node = new LanNode(2425, false, "self", "test", "本机", "", new Inbox())) {
            node.setSocketBinding(new LanNode.SocketBinding() {
                public void bind(java.net.DatagramSocket socket) { }
                public void bind(Socket socket) { }
                public boolean isLocalAddress(InetAddress ip) { return address.equals(ip); }
            });
            try (Socket socket = new Socket()) {
                LanNode.PeerConnector dial = (s, target) -> { throw new IOException("到达测试拨号器"); };
                assertThrows(LanNode.TransportUnavailableException.class,
                        () -> node.pool.connectSocket(socket, new InetSocketAddress(address, 2425), node.connections, null, dial));
                assertEquals("到达测试拨号器", assertThrows(IOException.class, () -> node.pool.connectSocket(socket,
                        new InetSocketAddress(address, 2426), node.connections, null, dial)).getMessage());
            }
        }
    }

    @Test public void failedPreparationPreservesNetworkErrorAndReachableDeviceCanReceive() throws Exception {
        File root = Files.createTempDirectory("connect-cleanup-").toFile();
        Inbox receiving = new Inbox();
        try (LanNode local = node(new File(root, "local"), "1".repeat(32), new Inbox());
             LanNode remote = node(new File(root, "remote"), "2".repeat(32), receiving)) {
            LanNode.Peer target = peer(remote);
            LanNode.PeerConnector connector = local.peerConnector;
            IOException unavailable = new IOException("目标网络不可达");
            local.peerConnector = (socket, address) -> { throw unavailable; };
            LanNode.Transfer preparation = new LanNode.Transfer();
            IOException failed = assertThrows(IOException.class, () -> local.verifyPeer(target, preparation));
            assertSame("清理异常覆盖了原始网络失败", unavailable, failed.getCause());
            assertNull(preparation.connecting);
            assertFalse(preparation.isCancelled());
            noConnections(local);

            local.peerConnector = connector;
            local.verifyPeer(target, new LanNode.Transfer());
            noConnections(local);
            File source = new File(root, "网络恢复.txt");
            byte[] content = "恢复连接后只发送这一批".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Files.write(source.toPath(), content);
            LanNode.Message sent = local.sendMessage(target, "文件", Collections.singletonList(source));
            LanNode.Message received = receiving.messages.poll(5, TimeUnit.SECONDS);
            assertNotNull("恢复后文件邀请未送达", received);
            assertEquals(sent.number, received.number);
            File saved = new File(root, "received.txt");
            remote.receiveFile(peer(local), received.number, received.files.get(0), saved,
                    new LanNode.Transfer(), null);
            assertArrayEquals(content, Files.readAllBytes(saved.toPath()));
            assertNull("旧失败准备产生重复邀请", receiving.messages.poll(150, TimeUnit.MILLISECONDS));
        }
    }

    @Test public void cancellationBeforeSocketReturnKeepsCancellationAndReleasesSlots() throws Exception {
        File root = Files.createTempDirectory("cancel-connect-").toFile();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        try (LanNode local = node(new File(root, "local"), "3".repeat(32), new Inbox());
             LanNode remote = node(new File(root, "remote"), "4".repeat(32), new Inbox())) {
            LanNode.Peer target = peer(remote);
            local.peerConnector = (socket, address) -> {
                entered.countDown();
                try {
                    if (!resume.await(5, TimeUnit.SECONDS)) throw new IOException("等待取消超时");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
                assertTrue("取消没有关闭在途连接", socket.isClosed());
                throw new IOException("连接已中断");
            };
            LanNode.Transfer preparation = new LanNode.Transfer();
            Future<IOException> outcome = worker.submit(() ->
                    assertThrows(IOException.class, () -> local.verifyPeer(target, preparation)));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            preparation.close();
            resume.countDown();
            assertTrue(outcome.get(5, TimeUnit.SECONDS).getMessage().contains("取消"));
            assertTrue(preparation.isCancelled());
            assertNull(preparation.connecting);
            noConnections(local);
        } finally {
            resume.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void noSocketOnCapacityFailureDoesNotMaskOrReleaseOtherConnections() throws Exception {
        File root = Files.createTempDirectory("quota-connect-").toFile();
        try (LanNode local = node(new File(root, "local"), "5".repeat(32), new Inbox());
             LanNode remote = node(new File(root, "remote"), "6".repeat(32), new Inbox())) {
            LanNode.Peer target = peer(remote);
            for (int i = 0; i < 16; i++) {
                assertTrue(local.registerConnection(new Socket(), LanNode.ConnectionClass.CONTROL, true));
            }
            assertThrows(LanNode.ConnectionCapacityException.class,
                    () -> local.verifyPeer(target, new LanNode.Transfer()));
            synchronized (local.gate) {
                assertEquals(16, local.controlActive);
                assertEquals(16, local.connections.size());
                assertEquals(16, local.outboundControls.size());
            }
        }
    }

    @Test public void fullToolSlotsWakePendingReverseWithoutWaitingForTimeout() throws Exception {
        File root = Files.createTempDirectory("reverse-capacity-").toFile();
        try (LanNode local = node(new File(root, "local"), "5".repeat(32), new Inbox());
             LanNode remote = node(new File(root, "remote"), "6".repeat(32), new Inbox())) {
            LanNode.Peer target = peer(remote);
            local.security().ensureTrusted(target.deviceId, target.fingerprint, target.name);
            local.peerConnector = (direct, address) -> {
                synchronized (local.gate) {
                    local.releaseConnection(direct);
                    for (int i = 0; i < 12; i++) assertTrue(local.registerConnection(new Socket(), LanNode.ConnectionClass.TOOL, true));
                    String ticket = local.reverseRequests.keySet().iterator().next();
                    try (Socket incoming = new Socket()) {
                        assertTrue(local.registerConnection(incoming, LanNode.ConnectionClass.CONTROL, false));
                        java.lang.reflect.Method accept = LanConnectionPool.class.getDeclaredMethod("acceptReverse",
                                Socket.class, java.io.InputStream.class);
                        accept.setAccessible(true);
                        byte[] bytes = ticket.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
                        assertEquals(false, accept.invoke(local.pool, incoming, new java.io.ByteArrayInputStream(bytes)));
                        local.releaseConnection(incoming);
                    } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
                }
                throw new IOException("直连已结束");
            };
            long start = System.nanoTime();
            assertThrows(LanNode.ConnectionCapacityException.class, () -> local.connectPeer(target, target.endpoint.getPort()));
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
            assertTrue(local.reverseRequests.isEmpty());
            assertEquals(12, local.toolActive);
        }
    }
}
