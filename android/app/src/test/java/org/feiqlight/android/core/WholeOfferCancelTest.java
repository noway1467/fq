package org.feiqlight.android.core;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.TestPorts;
import org.junit.Test;
import static org.junit.Assert.*;

public final class WholeOfferCancelTest {
    private static final LanNode.Listener QUIET = new LanNode.Listener() {
        public void peersChanged() { }
        public void error(String text) { }
        public void message(LanNode.Peer peer, LanNode.Message message, boolean update) { }
    };

    private static void await(BooleanSupplier ready) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!ready.getAsBoolean() && System.nanoTime() < end) Thread.sleep(10);
        assertTrue("等待回环节点超时", ready.getAsBoolean());
    }

    private static LanNode node(File root, String id, LanNode.Source source) throws Exception {
        LanNode node = new LanNode(TestPorts.chat(), true, id, "test", id, "", QUIET);
        node.setDeviceId(id);
        if (source != null) node.setSourceResolver(key -> source);
        node.configureSecurity(root, (name, code) -> true);
        node.start();
        return node;
    }

    @Test public void wholeCancellationStopsPreparingRetryAndSurvivesRestart() throws Exception {
        File root = Files.createTempDirectory("whole-cancel-").toFile();
        CountDownLatch hashing = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicBoolean block = new AtomicBoolean();
        LanNode.Source source = new LanNode.Source() {
            public String key() { return "cancel-source"; }
            public String name() { return "待发送.txt"; }
            public long size() { return 4; }
            public long modified() { return 1000; }
            public InputStream open(long offset) throws IOException {
                if (block.get()) {
                    hashing.countDown();
                    try {
                        if (!resume.await(10, TimeUnit.SECONDS)) throw new IOException("测试哈希等待超时");
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        throw new IOException(stopped);
                    }
                }
                return new ByteArrayInputStream(new byte[]{1, 2, 3, 4});
            }
        };
        ExecutorService worker = Executors.newSingleThreadExecutor();
        LanNode.Message stale;
        LanNode.Peer peer;
        try (LanNode receiver = node(new File(root, "b"), "b".repeat(32), null)) {
            try (LanNode sender = node(new File(root, "a"), "a".repeat(32), source)) {
                sender.probe(LanNode.endpoint("127.0.0.1:" + receiver.port()));
                await(() -> !sender.peers().isEmpty());
                peer = sender.peers().get(0);
                sender.verifyPeer(peer);
                LanNode.Message sent = sender.sendSources(peer, Collections.singletonList(source));
                await(() -> sender.pendingMessageCount() == 0);
                stale = sent.copy();
                stale.state = "发送失败";
                block.set(true);
                Future<Boolean> retry = worker.submit(() -> {
                    try {
                        sender.retryMessage(peer, stale);
                        return false;
                    } catch (IOException canceled) {
                        return true;
                    }
                });
                try {
                    assertTrue(hashing.await(10, TimeUnit.SECONDS));
                    assertTrue(sender.cancelOutgoing(peer.id(), sent.number, "已送达", true));
                } finally {
                    resume.countDown();
                }
                assertTrue("整批取消后在途重发重新建立了邀请", retry.get(10, TimeUnit.SECONDS));
                assertFalse(sender.offering(peer.id(), sent.number, 0));
            }
            try (LanNode reopened = node(new File(root, "a"), "a".repeat(32), source)) {
                stale.state = "发送失败";
                assertThrows(IOException.class, () -> reopened.retryMessage(peer, stale));
                assertFalse(reopened.offering(peer.id(), stale.number, 0));
            }
        } finally {
            resume.countDown();
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}
