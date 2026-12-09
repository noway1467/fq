package org.feiqlight.android;

import android.os.Looper;
import java.io.File;
import java.nio.file.Files;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class ReceiveRejectionTest {
    static LanNode.Message interrupted(ChatService service, LanNode.Peer peer, long packet) throws Exception {
        LanNode.Message message = new LanNode.Message();
        message.number = packet;
        message.time = 1;
        message.text = "中断入站附件";
        message.state = "已收到";
        message.files.add(new Protocol.Attachment(0, "saved.bin", 3, 123));
        message.files.add(new Protocol.Attachment(1, "partial.bin", 4096, 123));
        File saved = service.receivedFile(peer, packet, message.files.get(0));
        File target = service.receivedFile(peer, packet, message.files.get(1));
        Files.createDirectories(saved.toPath().getParent());
        Files.write(saved.toPath(), new byte[]{1, 2, 3});
        Files.write(LanNode.partialFile(peer, packet, message.files.get(1), target).toPath(), new byte[128]);
        service.io.submit(() -> service.store.message(peer, message, false, true)).get(5, TimeUnit.SECONDS);
        service.fileProgress(peer.id(), packet, 0, false, 100, "已保存", null);
        service.fileProgress(peer.id(), packet, 1, false, 25, "接收失败 · 点击续传", null);
        settle(service);
        return message;
    }

    static void checkOfflineRejection() throws Exception {
        for (boolean detached : new boolean[]{false, true}) {
            ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
            ChatService service = controller.get();
            java.util.List<String> errors = new java.util.ArrayList<>();
            service.observe(new ChatService.Observer() {
                public void changed() { }
                public void error(String text) { errors.add(text); }
            });
            LanNode local = null;
            try {
                settle(service);
                service.getSharedPreferences("settings", 0).edit().putBoolean(ReceivedStorage.AUTO, false).commit();
                LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + TestPorts.chat()),
                        "offline", "host", "离线发送方", "");
                peer.deviceId = (detached ? "1" : "2").repeat(32);
                if (!detached) {
                    local = new LanNode(TestPorts.chat(), true, "reject-local", "host", "本机", "", new LanNode.Listener() {
                        public void peersChanged() { }
                        public void error(String text) { }
                        public void message(LanNode.Peer sender, LanNode.Message message, boolean update) { }
                    });
                    local.start();
                    service.node = local;
                    var udp = LanNode.class.getDeclaredField("udp");
                    udp.setAccessible(true);
                    ((java.net.DatagramSocket)udp.get(local)).close();
                }
                LanNode.Message message = interrupted(service, peer, 901);
                File saved = service.receivedFile(peer, 901, message.files.get(0));
                File target = service.receivedFile(peer, 901, message.files.get(1));
                service.reject(peer, 901);
                settle(service);
                LanNode.Message stored = service.store.findMessage(peer.id(), 901, false);
                assertEquals("已接收 1 / 2 · 已拒绝 1", stored.state);
                assertEquals(message.text, stored.text);
                assertEquals(2, stored.files.size());
                assertFalse(LanNode.partialFile(peer, 901, message.files.get(1), target).exists());
                assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(saved.toPath()));
                assertEquals("已保存", service.progress(peer.id(), 901, 0, false).state);
                assertEquals("已拒绝", service.progress(peer.id(), 901, 1, false).state);
                assertEquals(0, service.progress(peer.id(), 901, 1, false).percent);
                assertTrue(errors.toString(), errors.stream().anyMatch(text -> text.contains("已本地拒收")
                        && (text.contains("连接后") || text.contains("无法排队") || text.contains("自动同步"))));
                assertTrue(service.waiting.isEmpty());
            } finally {
                if (local != null) local.close();
                controller.destroy();
            }
        }
    }
    private static void settle(ChatService service) throws Exception {
        for (int i = 0; i < 4; i++) {
            service.io.submit(() -> {}).get(3, TimeUnit.SECONDS);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50));
        }
    }

    private static void waitFor(ChatService service, BooleanSupplier done) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!done.getAsBoolean() && System.nanoTime() < until) {
            settle(service);
            Thread.sleep(10);
        }
        assertTrue("等待接收任务收尾超时", done.getAsBoolean());
    }

    @Test public void wholeRejectionWaitsForEveryWriterAndCompletesOnce() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch[] release = {new CountDownLatch(1), new CountDownLatch(1)};
        try {
            settle(service);
            service.getSharedPreferences("settings", 0).edit().putBoolean(ReceivedStorage.AUTO, false).commit();
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + TestPorts.chat()),
                    "reject-remote", "test", "发送方", "");
            LanNode.Message message = new LanNode.Message();
            message.number = 915;
            message.time = System.currentTimeMillis();
            message.state = "已收到";
            message.text = "同批两份文件";
            byte[] bytes = {1, 2, 3};
            for (int id = 0; id < 2; id++)
                message.files.add(new Protocol.Attachment(id, "file-" + id + ".txt", bytes.length, 0));
            service.incoming(peer, message, false);
            settle(service);
            for (int id = 0; id < 2; id++) {
                ChatService.ReceiveRequest request = new ChatService.ReceiveRequest(peer, message.number, message.files.get(id));
                File target = service.receivedFile(peer, message.number, request.file);
                CountDownLatch barrier = release[id];
                // 模拟保存提供方已接受写入，取消后仍会迟到提交；使用实际工作线程和 SQLite 收尾。
                service.receiveJob(request, task -> {
                    started.countDown();
                    if (!barrier.await(10, TimeUnit.SECONDS)) throw new AssertionError("夹具未释放");
                    Files.createDirectories(target.toPath().getParent());
                    Files.write(target.toPath(), bytes);
                }, () -> service.receives.finishReceive(request, target));
            }
            assertTrue(started.await(3, TimeUnit.SECONDS));
            AtomicInteger completed = new AtomicInteger();
            service.receives.reject(peer, message.number, null, () -> {
                assertEquals(2, service.store.findMessage(peer.id(), message.number, false).files.size());
                completed.incrementAndGet();
            });
            service.receives.reject(peer, message.number, null, completed::incrementAndGet);
            service.deleteAttachmentRecord(peer, message, 0);
            settle(service);
            release[0].countDown();
            waitFor(service, () -> service.activeReceives.size() == 1);
            assertEquals("另一个接收线程退出前不能改写整批历史", 2,
                    service.store.findMessage(peer.id(), message.number, false).files.size());
            assertEquals(0, completed.get());
            release[1].countDown();
            waitFor(service, () -> service.activeReceives.isEmpty() && completed.get() == 1);
            settle(service);
            assertEquals(1, completed.get());
            assertEquals(1, service.store.findMessage(peer.id(), message.number, false).files.size());
            assertEquals(1, service.store.findMessage(peer.id(), message.number, false).files.get(0).id);
            assertEquals("已保存", service.progress(peer.id(), message.number, 1, false).state);
            for (int id = 0; id < 2; id++) {
                File saved = service.receivedFile(peer, message.number, message.files.get(id));
                assertArrayEquals(bytes, Files.readAllBytes(saved.toPath()));
            }
        } finally {
            for (CountDownLatch barrier : release) barrier.countDown();
            controller.destroy();
        }
    }

    @Test public void cancelImmediatelyAfterPauseDiscardsPartialAndDoesNotReturnToPaused() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        try {
            settle(service);
            service.getSharedPreferences("settings", 0).edit().putBoolean(ReceivedStorage.AUTO, false).commit();
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + TestPorts.chat()),
                    "pause-cancel", "test", "发送方", "");
            LanNode.Message message = new LanNode.Message();
            message.number = 916;
            message.time = System.currentTimeMillis();
            message.text = "暂停后取消的附件";
            message.state = "已收到";
            message.files.add(new Protocol.Attachment(0, "partial.bin", 10, 0));
            service.incoming(peer, message, false);
            settle(service);
            assertNotNull(service.store.findMessage(peer.id(), message.number, false));
            ChatService.ReceiveRequest request = new ChatService.ReceiveRequest(peer, message.number, message.files.get(0));
            File target = service.receivedFile(peer, message.number, request.file);
            File part = LanNode.partialFile(peer, message.number, request.file, target);
            Files.createDirectories(part.toPath().getParent());
            Files.write(part.toPath(), new byte[] {1, 2, 3});
            service.receiveJob(request, task -> {
                started.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("夹具未释放");
            }, () -> service.receives.finishReceive(request, target));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            service.pauseFile(peer.id(), message.number, 0);
            assertTrue(request.task.isPaused());
            service.cancelFile(peer.id(), message.number, 0);
            release.countDown();
            waitFor(service, () -> service.activeReceives.isEmpty() && !part.exists());
            settle(service);
            assertEquals("已取消 · 点击重试", service.progress(peer.id(), message.number, 0, false).state);
            assertEquals(1, service.store.findMessage(peer.id(), message.number, false).files.size());
        } finally {
            release.countDown();
            controller.destroy();
        }
    }

    @Test public void failedCancellationKeepsWriterQueueAndPartialUntilOriginalPacketCommits() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        try {
            settle(service);
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + TestPorts.chat()), "io", "test", "发送方", "");
            LanNode.Message message = new LanNode.Message();
            message.number = 917;
            message.state = "已收到";
            message.text = "保留配文";
            for (int i = 0; i < 2; i++) message.files.add(new Protocol.Attachment(i, "part" + i, 8, 1));
            service.incoming(peer, message, false);
            settle(service);
            ChatService.ReceiveRequest active = new ChatService.ReceiveRequest(peer, message.number, message.files.get(0));
            File target = service.receivedFile(peer, message.number, active.file);
            File part = LanNode.partialFile(peer, message.number, active.file, target);
            Files.createDirectories(part.toPath().getParent());
            Files.write(part.toPath(), new byte[]{4, 2});
            service.receiveJob(active, task -> {
                started.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
            }, () -> service.receives.finishReceive(active, target));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            service.store.getWritableDatabase().execSQL("CREATE TRIGGER deny_last BEFORE INSERT ON transfer_states "
                    + "WHEN NEW.task LIKE '%/1/false' BEGIN SELECT RAISE(ABORT,'第二项写入失败'); END");
            assertThrows(IllegalStateException.class, () -> service.receives.offerCanceled(peer, message.number));
            settle(service);
            assertFalse(active.offerCanceled);
            assertFalse(active.task.isCancelled());
            assertFalse(service.incomingOfferCanceled(peer.id(), message.number));
            assertFalse(service.waiting.isEmpty());
            assertArrayEquals(new byte[]{4, 2}, Files.readAllBytes(part.toPath()));
            try (ChatStore reopened = new ChatStore(service)) {
                assertTrue(reopened.incomingCancellations().isEmpty());
                assertNull(reopened.transfer(ChatService.fileKey(peer.id(), message.number, 0, false)));
                assertEquals("已收到", reopened.findMessage(peer.id(), message.number, false).state);
            }
            service.store.getWritableDatabase().execSQL("DROP TRIGGER deny_last");
            service.receives.offerCanceled(peer, message.number);
            assertTrue(active.task.isCancelled());
            release.countDown();
            waitFor(service, () -> service.activeReceives.isEmpty() && !part.exists());
            assertTrue(service.waiting.isEmpty());
            assertEquals("对方已取消发送", service.store.findMessage(peer.id(), message.number, false).state);
        } finally {
            release.countDown();
            controller.destroy();
        }
    }
}
