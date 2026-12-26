package org.feiqlight.android;

import android.os.Looper;
import android.provider.DocumentsContract;
import java.io.File;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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
                assertMixedRefusal(service, peer, stored);
                assertEquals(message.text, stored.text);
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
    static void assertMixedRefusal(ChatService service, LanNode.Peer peer, LanNode.Message message) {
        assertEquals(2, message.files.size());
        assertEquals("已接收 1 / 2 · 已拒绝 1", message.state);
        String key = ChatService.fileKey(peer.id(), message.number, message.files.get(1).id, false);
        assertEquals("已拒绝", service.store.transfer(key).state);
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

    @Test public void failedHistoryDeletionPreservesPartialUntilRetryCommits() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        try {
            settle(service);
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + TestPorts.chat()),
                    "history", "test", "历史联系人", "");
            for (boolean clear : new boolean[]{false, true}) {
                LanNode.Message message = interrupted(service, peer, clear ? 802 : 801);
                Protocol.Attachment file = message.files.get(1);
                File target = service.receivedFile(peer, message.number, file);
                File part = LanNode.partialFile(peer, message.number, file, target);
                byte[] bytes = Files.readAllBytes(part.toPath());
                List<Boolean> results = new ArrayList<>();
                Runnable delete = () -> {
                    if (clear) service.removeConversation(peer.id(), true, false, results::add);
                    else service.deleteMessages(peer.id(), Collections.singletonList(message), results::add);
                };
                service.io.submit(() -> service.store.getWritableDatabase().execSQL(
                        "CREATE TRIGGER stop_delete BEFORE DELETE ON messages BEGIN SELECT RAISE(ABORT,'模拟写入失败'); END"))
                        .get(5, TimeUnit.SECONDS);
                delete.run();
                waitFor(service, () -> !results.isEmpty());
                assertEquals(Collections.singletonList(false), results);
                try (ChatStore reader = new ChatStore(service)) {
                    assertNotNull(reader.findMessage(peer.id(), message.number, false));
                    assertArrayEquals(bytes, Files.readAllBytes(part.toPath()));
                    service.io.submit(() -> service.store.getWritableDatabase().execSQL("DROP TRIGGER stop_delete"))
                            .get(5, TimeUnit.SECONDS);
                    delete.run();
                    waitFor(service, () -> results.size() == 2);
                    assertTrue(results.get(1));
                    assertNull(reader.findMessage(peer.id(), message.number, false));
                    assertFalse(part.exists());
                    File saved = service.receivedFile(peer, message.number, message.files.get(0));
                    assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(saved.toPath()));
                }
            }
        } finally {
            controller.destroy();
        }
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
            List<String> notices = new ArrayList<>();
            service.observe(new ChatService.Observer() {
                public void changed() { }
                public void error(String text) { notices.add(text); }
            });
            service.deleteAttachmentRecord(peer, message, 0);
            settle(service);
            assertTrue(service.activeReceives.get(ChatService.fileKey(peer.id(), message.number, 0, false)).rejected);
            service.reject(peer, message.number);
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
            assertFalse(notices.toString(), notices.stream().anyMatch(text -> text.contains("已本地拒收")));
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

    @Test public void activeSingleRejectionKeepsFirstDeletionUntilWriterExits() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        try {
            settle(service);
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:31234"), "single", "host", "发送方", "");
            LanNode.Message message = interrupted(service, peer, 942);
            ChatService.ReceiveRequest writer = new ChatService.ReceiveRequest(peer, message.number, message.files.get(1));
            File target = service.receivedFile(peer, writer.packet, writer.file);
            File part = LanNode.partialFile(peer, writer.packet, writer.file, target);
            service.receivedFileOperations.add(target);
            service.receiveJob(writer, task -> {
                started.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
            }, () -> service.receives.finishReceive(writer, target));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            AtomicInteger first = new AtomicInteger(), duplicate = new AtomicInteger();
            service.reject(peer, writer.packet, writer.file.id);
            settle(service);
            assertTrue(writer.task.isCancelled());
            service.receives.reject(peer, writer.packet, writer.file.id, first::incrementAndGet);
            settle(service);
            service.receives.reject(peer, writer.packet, writer.file.id, duplicate::incrementAndGet);
            settle(service);
            assertEquals(0, first.get() + duplicate.get());
            assertTrue(part.isFile());
            release.countDown();
            waitFor(service, () -> service.activeReceives.isEmpty() && !service.receivedFileOperations.contains(target));
            settle(service);
            assertEquals(1, first.get());
            assertEquals(0, duplicate.get());
            assertFalse(part.exists());
            assertEquals("已拒绝", service.store.incomingFile(peer.id(), writer.packet, writer.file.id).state);
        } finally {
            release.countDown();
            controller.destroy();
        }
    }

    @Test public void restartReviewsUnfinishedRefusalBeforeNotifyingSender() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:31234"), "review", "test", "发送方", "");
        peer.deviceId = "a".repeat(32);
        peer.fingerprint = "b".repeat(64);
        try {
            settle(service);
            LanNode.Message msg = new LanNode.Message();
            msg.number = 718;
            msg.state = "已收到";
            msg.text = "退出期间完成保存";
            msg.files.add(new Protocol.Attachment(0, "saved.txt", 3, 0));
            msg.files.add(new Protocol.Attachment(1, "refused.txt", 3, 0));
            service.store.message(peer, msg, false, true);
            String key = ChatService.fileKey(peer.id(), msg.number, 0, false);
            service.activeReceives.put(key, new ChatService.ReceiveRequest(peer, msg.number, msg.files.get(0)));
            IncomingOfferCompletion.commit(service, peer, msg.number, IncomingOfferCompletion.REFUSED, null, null, null);
            assertEquals(2, android.database.DatabaseUtils.queryNumEntries(service.store.getReadableDatabase(), "rejection_review"));
            assertEquals(0, android.database.DatabaseUtils.queryNumEntries(service.store.getReadableDatabase(), "pending_rejections"));
            File kept = service.receivedFile(peer, msg.number, msg.files.get(0));
            Files.createDirectories(kept.toPath().getParent());
            Files.write(kept.toPath(), new byte[]{1, 2, 3});
            service.activeReceives.remove(key);
        } finally {
            controller.destroy();
            assertTrue(service.io.awaitTermination(5, TimeUnit.SECONDS));
        }
        ServiceController<ChatService> restored = Robolectric.buildService(ChatService.class).create();
        try {
            settle(restored.get());
            ChatStore store = restored.get().store;
            assertEquals(0, android.database.DatabaseUtils.queryNumEntries(store.getReadableDatabase(), "rejection_review"));
            assertEquals(1, android.database.DatabaseUtils.queryNumEntries(store.getReadableDatabase(), "pending_rejections"));
            assertEquals(1, android.database.DatabaseUtils.longForQuery(store.getReadableDatabase(),
                    "SELECT file FROM pending_rejections", null));
            assertEquals("已保存", store.transfer(ChatService.fileKey(peer.id(), 718, 0, false)).state);
        } finally { restored.destroy(); }
    }

    @Test public void stoppingWithARejectedWriterReleasesItsReservationAndDropsDeletion() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        boolean destroyed = false;
        try {
            settle(service);
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:31234"), "stop", "host", "发送方", "");
            LanNode.Message message = interrupted(service, peer, 945);
            ChatService.ReceiveRequest writer = new ChatService.ReceiveRequest(peer, message.number, message.files.get(1));
            File target = service.receivedFile(peer, writer.packet, writer.file);
            service.receivedFileOperations.add(target);
            service.receiveJob(writer, task -> {
                started.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
            }, () -> service.receives.finishReceive(writer, target));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            AtomicBoolean deleted = new AtomicBoolean();
            service.receives.reject(peer, writer.packet, writer.file.id, () -> deleted.set(true));
            settle(service);
            assertTrue(writer.rejected && service.receivedFileOperations.contains(target));
            controller.destroy();
            destroyed = true;
            assertTrue(service.receiveWorker.awaitTermination(3, TimeUnit.SECONDS));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse(service.receives.rejecting(peer.id(), writer.packet, writer.file.id));
            assertFalse(service.receivedFileOperations.contains(target));
            assertFalse(deleted.get());
        } finally {
            release.countDown();
            if (!destroyed) controller.destroy();
        }
    }

    @Test public void drainStartsAnotherPeerWhileFirstInvitationIsBeingRejected() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        try (LanNode node = new LanNode(TestPorts.chat(), true, "queue", "host", "本机", "", new LanNode.Listener() {
            public void peersChanged() { }
            public void error(String text) { }
            public void message(LanNode.Peer peer, LanNode.Message message, boolean update) { }
        })) {
            settle(service);
            service.getSharedPreferences("settings", 0).edit().putBoolean(ReceivedStorage.AUTO, true).commit();
            LanNode.Peer first = new LanNode.Peer(LanNode.endpoint("127.0.0.1:31234"), "first", "host", "甲", "");
            LanNode.Peer other = new LanNode.Peer(LanNode.endpoint("127.0.0.1:31235"), "other", "host", "乙", "");
            LanNode.Message message = new LanNode.Message();
            message.number = 943;
            message.text = "排队中的附件";
            message.state = "已收到";
            Protocol.Attachment file = new Protocol.Attachment(0, "queued.bin", 3, 0);
            message.files.add(file);
            for (LanNode.Peer sender : new LanNode.Peer[]{first, other}) {
                service.store.message(sender, message, false, false);
                service.receives.enqueue(sender, message);
            }
            File saved = service.receivedFile(other, message.number, file);
            Files.createDirectories(saved.toPath().getParent());
            Files.write(saved.toPath(), new byte[]{3, 2, 1});
            node.start();
            service.node = node;
            service.reject(first, message.number);
            service.drainReceives();
            assertTrue(service.waiting.containsKey(service.receivedFile(first, message.number, file).getName()));
            assertTrue("排头的拒收挡住了另一联系人", service.activeReceives.containsKey(
                    ChatService.fileKey(other.id(), message.number, file.id, false)));
            waitFor(service, () -> service.activeReceives.isEmpty() && service.waiting.isEmpty());
            assertEquals("已保存", service.store.incomingFile(other.id(), message.number, file.id).state);
        } finally {
            service.node = null;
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
            service.reject(peer, message.number);
            settle(service);
            assertFalse(service.receives.rejecting(peer.id(), message.number, active.file.id));
            assertFalse("本地拒收写失败提前停止了接收", active.rejected || active.task.isCancelled());
            assertFalse("本地拒收写失败移除了排队项", service.waiting.isEmpty());
            assertArrayEquals(new byte[]{4, 2}, Files.readAllBytes(part.toPath()));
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

    @Test public void authoritativeReadExitSurvivesCacheEvictionAndGuardsTerminalStates() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        try {
            settle(service);
            service.getSharedPreferences("settings", 0).edit().putInt("concurrent_receive_limit", 1).commit();
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + TestPorts.chat()), "auth", "test", "对端", "");
            LanNode.Message refusedMsg = new LanNode.Message();
            refusedMsg.number = 930;
            refusedMsg.state = "已收到";
            refusedMsg.text = "";
            refusedMsg.files.add(new Protocol.Attachment(0, "refused.bin", 16, 1));
            refusedMsg.files.add(new Protocol.Attachment(1, "canceled.bin", 16, 1));
            LanNode.Message savedMsg = new LanNode.Message();
            savedMsg.number = 931;
            savedMsg.state = "已收到";
            savedMsg.text = "";
            savedMsg.files.add(new Protocol.Attachment(0, "saved.bin", 16, 1));
            LanNode.Message busyMsg = new LanNode.Message();
            busyMsg.number = 932;
            busyMsg.state = "已收到";
            busyMsg.text = "";
            busyMsg.files.add(new Protocol.Attachment(0, "busy.bin", 16, 1));
            LanNode.Message outMsg = new LanNode.Message();
            outMsg.number = 933;
            outMsg.outgoing = true;
            outMsg.state = "已送达";
            outMsg.text = "";
            outMsg.files.add(new Protocol.Attachment(0, "sent.bin", 16, 1));
            service.io.submit(() -> {
                service.store.message(peer, refusedMsg, false, true);
                service.store.message(peer, savedMsg, false, true);
                service.store.message(peer, busyMsg, false, true);
                service.store.message(peer, outMsg, false, true);
                service.store.transfer(ChatService.fileKey(peer.id(), 930, 0, false), peer.id(), 930, 0, "已拒绝");
                service.store.incomingCancellation(peer.id() + ":930:1");
                service.store.transfer(ChatService.fileKey(peer.id(), 931, 0, false), peer.id(), 931, 100, "已保存");
                service.store.transfer(ChatService.fileKey(peer.id(), 933, 0, true), peer.id(), 933, 100, "对方已校验保存");
            }).get();
            // 模拟 2000 条内存缓存淘汰：主线程缓存全空，仅剩数据库权威状态。
            service.fileProgress.clear();
            service.replayProgress.clear();
            String refusedKey = ChatService.fileKey(peer.id(), 930, 0, false);
            String canceledKey = ChatService.fileKey(peer.id(), 930, 1, false);
            String savedKey = ChatService.fileKey(peer.id(), 931, 0, false);
            String outKey = ChatService.fileKey(peer.id(), 933, 0, true);

            // 1. 数据库写入守卫：缓存淘汰后迟到状态不能倒退已拒绝、已取消、已保存或对方已校验保存终态。
            service.io.submit(() -> {
                service.store.transfer(refusedKey, peer.id(), 930, 40, "接收中 · 点击取消");
                service.store.transfer(canceledKey, peer.id(), 930, 20, "排队中");
                service.store.transfer(savedKey, peer.id(), 931, 0, "已暂停");
                service.store.transfer(savedKey, peer.id(), 931, 0, "已取消 · 点击重试");
                service.store.transfer(outKey, peer.id(), 933, 30, "发送中");
            }).get();
            assertEquals("已拒绝", service.store.transfer(refusedKey).state);
            assertNull(service.store.transfer(canceledKey));
            assertEquals("已保存", service.store.transfer(savedKey).state);
            assertEquals("对方已校验保存", service.store.transfer(outKey).state);
            service.fileProgress(peer.id(), 933, 0, true, 30, "发送中", null);
            settle(service);
            assertEquals("对方已校验保存", service.progress(peer.id(), 933, 0, true).state);

            String busyKey = ChatService.fileKey(peer.id(), 932, 0, false);
            service.io.submit(() -> service.store.getWritableDatabase().execSQL(
                    "CREATE TRIGGER deny_progress BEFORE INSERT ON transfer_states WHEN NEW.packet=932 "
                            + "BEGIN SELECT RAISE(ABORT,'写入失败'); END")).get();
            service.fileProgress(peer.id(), 932, 0, false, 0, "已暂停", null);
            settle(service);
            assertNull(service.progress(peer.id(), 932, 0, false));
            assertNull(service.store.transfer(busyKey));
            service.io.submit(() -> service.store.getWritableDatabase().execSQL("DROP TRIGGER deny_progress")).get();
            service.fileProgress(peer.id(), 932, 0, false, 0, "已暂停", null);
            settle(service);
            assertEquals("已暂停", service.store.transfer(busyKey).state);

            // 2. 正向允许：外部删文件后重新接收已保存项（已保存 -> 排队中 -> 本机文件已删除）不受误拦。
            service.io.submit(() -> {
                assertFalse(service.store.transfer(savedKey, peer.id(), 931, 0, "排队中"));
                assertTrue(service.store.transfer(savedKey, peer.id(), 931, 0, "排队中", true));
                service.store.transfer(savedKey, peer.id(), 931, 0, "本机文件已删除");
            }).get();
            assertEquals("本机文件已删除", service.store.transfer(savedKey).state);

            // 3. 缓存淘汰后调用 cancelFile / pauseFile 不能覆写已拒绝、已取消或已删除终态。
            service.cancelFile(peer.id(), 930, 0);
            service.pauseFile(peer.id(), 930, 0);
            service.cancelFile(peer.id(), 930, 1);
            service.pauseFile(peer.id(), 931, 0);
            service.cancelFile(peer.id(), 931, 0);
            settle(service);
            assertEquals("已拒绝", service.store.transfer(refusedKey).state);
            assertNull(service.store.transfer(canceledKey));
            assertEquals("本机文件已删除", service.store.transfer(savedKey).state);

            // 4. 并发接收槽满且缓存淘汰时，尝试接收已拒绝项会被撤出 waiting 并还原权威终态。
            ChatService.ReceiveRequest blocker = new ChatService.ReceiveRequest(peer, 932, busyMsg.files.get(0));
            File blockerTarget = service.receivedFile(peer, 932, blocker.file);
            service.receiveJob(blocker, task -> {
                started.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
            }, () -> service.receives.finishReceive(blocker, blockerTarget));
            assertTrue(started.await(2, TimeUnit.SECONDS));
            service.fileProgress.clear();
            service.receive(peer, 930, refusedMsg.files.get(0));
            service.receive(peer, 930, refusedMsg.files.get(0));
            settle(service);
            assertTrue("已拒绝附件未被撤出等待队列", service.waiting.isEmpty());
            assertEquals("已拒绝", service.store.transfer(refusedKey).state);
            assertEquals("已拒绝", service.progress(peer.id(), 930, 0, false).state);
            service.receive(peer, 931, savedMsg.files.get(0));
            settle(service);
            assertTrue(service.receivedBefore.contains(savedKey));
            service.cancelFile(peer.id(), 931, 0);
            settle(service);
            assertEquals("本机文件已删除", service.store.transfer(savedKey).state);
            assertFalse(service.receivedBefore.contains(savedKey));
            // 再次发起重收，暂停后已经离开等待队列，此时取消仍须清掉本次断点。
            Protocol.Attachment savedFile = savedMsg.files.get(0);
            service.receive(peer, savedMsg.number, savedFile);
            settle(service);
            File target = service.receivedFile(peer, savedMsg.number, savedFile);
            File part = LanNode.partialFile(peer, savedMsg.number, savedFile, target);
            Files.createDirectories(part.toPath().getParent());
            Files.write(part.toPath(), new byte[]{1, 2, 3});
            service.pauseFile(peer.id(), savedMsg.number, savedFile.id);
            settle(service);
            assertTrue(service.waiting.isEmpty());
            assertEquals("已暂停", service.store.transfer(savedKey).state);
            assertTrue(part.isFile());
            service.cancelFile(peer.id(), savedMsg.number, savedFile.id);
            settle(service);
            assertEquals("本机文件已删除", service.store.transfer(savedKey).state);
            assertEquals("本机文件已删除", service.progress(peer.id(), savedMsg.number, savedFile.id, false).state);
            assertFalse(part.exists());
            assertFalse(service.receivedBefore.contains(savedKey));
            release.countDown();
            waitFor(service, () -> service.activeReceives.isEmpty());

            // 5. fileTasks 与 ChatPageResolver 通过单一读出口融合 transfer_states、incoming_cancellations 与 replayProgress。
            java.util.List<ChatStore.FileTask> tasks = service.io.submit(() -> service.store.fileTasks()).get();
            ChatStore.FileTask canceledTask = tasks.stream()
                    .filter(item -> item.message.number == 930 && item.file.id == 1)
                    .findFirst().orElseThrow(AssertionError::new);
            assertNotNull(canceledTask.savedProgress);
            assertEquals("对方已取消发送", canceledTask.savedProgress.state);

            service.fileProgress.clear();
            service.fileProgress(peer.id(), 933, 0, true, 55, "重新发送中", 1024, null);
            java.util.concurrent.atomic.AtomicReference<ChatService.ChatPage> resolved =
                    new java.util.concurrent.atomic.AtomicReference<>();
            service.chatPage(peer.id(), null, () -> true, resolved::set, err -> { throw new AssertionError(err); });
            waitFor(service, () -> resolved.get() != null);
            assertEquals("已拒绝", resolved.get().progress.get(refusedKey).state);
            assertEquals("对方已取消发送", resolved.get().progress.get(canceledKey).state);
            assertEquals("重新发送中", resolved.get().progress.get(outKey).state);
            service.fileProgress(peer.id(), 933, 0, true, 55,
                    org.feiqlight.android.core.TransferStage.REPLAY_INTERRUPTED, null);
            MainActivity activity = Robolectric.buildActivity(MainActivity.class).get();
            activity.selected = peer.id();
            activity.service = service;
            activity.chatFileProgress.putAll(resolved.get().progress);
            assertEquals("对方已校验保存", activity.cardUi.chatProgress(outMsg, outMsg.files.get(0)).state);

            // 单项取消先于邀请落盘，重启时只有取消键。随后整批拒收仍须保留两种逐项结果。
            service.reject(peer, 930);
            settle(service);
            LanNode.Message mixed = service.store.findMessage(peer.id(), 930, false);
            assertEquals(2, mixed.files.size());
            assertEquals("已接收 0 / 2 · 已拒绝 1 · 对方已取消发送 1", mixed.state);
            assertEquals("对方已取消发送", service.store.transfer(canceledKey).state);

        } finally {
            release.countDown();
            controller.destroy();
        }
    }

    @Test public void deletingStoredFileRequiresDatabaseWriteAndReleasesReservationForRetry() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        try {
            settle(service);
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:31234"), "delete", "test", "发送方", "");
            LanNode.Message message = interrupted(service, peer, 941);
            Protocol.Attachment file = message.files.get(0);
            File target = service.receivedFile(peer, message.number, file);
            String key = ChatService.fileKey(peer.id(), message.number, file.id, false);
            var db = service.store.getWritableDatabase();
            db.setForeignKeyConstraintsEnabled(true);
            db.execSQL("CREATE TABLE delete_parent(id INTEGER PRIMARY KEY)");
            db.execSQL("CREATE TABLE delete_child(id INTEGER REFERENCES delete_parent(id) DEFERRABLE INITIALLY DEFERRED)");
            db.execSQL("CREATE TRIGGER fail_delete AFTER INSERT ON transfer_states WHEN NEW.state='本机文件已删除' "
                    + "BEGIN INSERT INTO delete_child VALUES(1); END");
            service.deleteReceivedFile(peer, message.number, file);
            settle(service);
            assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(target.toPath()));
            assertFalse(service.receivedFileOperations.contains(target));
            assertEquals("已保存", service.progress(peer.id(), message.number, file.id, false).state);
            try (ChatStore reopened = new ChatStore(service)) {
                assertEquals("已保存", reopened.transfer(key).state);
            }
            db.execSQL("DROP TRIGGER fail_delete");
            service.deleteReceivedFile(peer, message.number, file);
            settle(service);
            assertFalse(target.exists());
            assertEquals("本机文件已删除", service.store.transfer(key).state);
        } finally { controller.destroy(); }
    }

    @Test public void batchDeletionPublishesCommittedPrefixAndKeepsFailedFileForRetry() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        CountDownLatch unblock = new CountDownLatch(1);
        try {
            settle(service);
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:31234"), "batch", "host", "发送方", "");
            LanNode.Message message = interrupted(service, peer, 944);
            File first = service.receivedFile(peer, message.number, message.files.get(0));
            File second = service.receivedFile(peer, message.number, message.files.get(1));
            byte[] bytes = new byte[(int)message.files.get(1).size];
            new java.util.Random(944).nextBytes(bytes);
            Files.write(second.toPath(), bytes);
            service.fileProgress(peer.id(), message.number, 1, false, 100, "已保存", null);
            settle(service);
            List<ChatService.BatchFileDeleteResult> results = new ArrayList<>();
            List<String> errors = new ArrayList<>();
            service.observe(new ChatService.Observer() {
                public void changed() { }
                public void error(String text) { errors.add(text); }
            });
            service.io.submit(() -> unblock.await(5, TimeUnit.SECONDS));
            Runnable delete = () -> service.deleteReceivedFiles(peer.id(), Collections.singletonList(message), results::add);
            delete.run();
            service.connectionEpoch++;
            unblock.countDown();
            settle(service);
            assertTrue(first.exists() && second.exists() && results.isEmpty() && service.receivedFileOperations.isEmpty());

            var db = service.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_second BEFORE INSERT ON transfer_states WHEN NEW.task LIKE '%/1/false' "
                    + "AND NEW.state='本机文件已删除' BEGIN SELECT RAISE(ABORT,'第二项删除写失败'); END");
            delete.run();
            settle(service);
            assertTrue(errors.toString(), errors.stream().anyMatch(text -> text.contains("第二项删除写失败")));
            assertTrue(results.isEmpty() && service.receivedFileOperations.isEmpty());
            assertFalse(first.exists());
            assertArrayEquals(bytes, Files.readAllBytes(second.toPath()));
            try (ChatStore reopened = new ChatStore(service)) {
                for (int id = 0; id < 2; id++) {
                    String expected = id == 0 ? "本机文件已删除" : "已保存";
                    assertEquals(expected, reopened.incomingFile(peer.id(), message.number, id).state);
                    assertEquals(expected, service.progress(peer.id(), message.number, id, false).state);
                }
            }
            db.execSQL("DROP TRIGGER deny_second");
            FileFeaturesTest.Docs docs = FileFeaturesTest.provider(service);
            android.net.Uri tree = DocumentsContract.buildTreeDocumentUri("feiq.documents", "root");
            service.storage.choose(tree, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            android.net.Uri saved = service.storage.save(second, message.files.get(1).name, new LanNode.Transfer());
            File document = docs.files.get(DocumentsContract.getDocumentId(saved));
            docs.refuseDelete = true;
            delete.run();
            settle(service);
            assertTrue(results.isEmpty() && service.receivedFileOperations.isEmpty());
            assertArrayEquals(bytes, Files.readAllBytes(document.toPath()));
            assertEquals(saved, service.storage.saved(second));
            assertEquals("已保存", service.store.incomingFile(peer.id(), message.number, 1).state);
            docs.refuseDelete = false;
            delete.run();
            settle(service);
            assertEquals(1, results.size());
            assertEquals(1, results.get(0).deleted);
            assertEquals(1, results.get(0).skippedDeleted);
            assertFalse(document.exists());
            assertNull(service.storage.saved(second));
            assertEquals("本机文件已删除", service.store.incomingFile(peer.id(), message.number, 1).state);
        } finally {
            unblock.countDown();
            controller.destroy();
        }
    }

    @Test public void commitPublishesOnlyToItsConnectionAndReturnsFatalCommitFailure() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        try {
            settle(service);
            long epoch = service.receiveEpoch();
            AssertionError fatal = new AssertionError("模拟持久化线程错误");
            var caller = java.util.concurrent.CompletableFuture.runAsync(() -> CommitPublish.commitBlocking(service, epoch, () -> {
                throw fatal;
            }, null));
            try {
                caller.get(3, TimeUnit.SECONDS);
                fail("提交错误没有返回到调用线程");
            } catch (java.util.concurrent.ExecutionException failure) {
                assertSame(fatal, failure.getCause());
            }
            AtomicBoolean published = new AtomicBoolean();
            AtomicBoolean cleaned = new AtomicBoolean();
            CountDownLatch wrote = new CountDownLatch(1);
            CommitPublish.commitAsync(service, captured -> wrote.countDown(), () -> published.set(true), () -> cleaned.set(true));
            assertTrue(wrote.await(3, TimeUnit.SECONDS));
            service.connectionEpoch++;
            settle(service);
            assertFalse("切网后旧提交发布到了新连接", published.get());
            assertTrue("切网后没有释放占用", cleaned.get());
        } finally { controller.destroy(); }
    }
}
