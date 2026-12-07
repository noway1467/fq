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
            service.receives.reject(peer, message.number, null, completed::incrementAndGet);
            service.receives.reject(peer, message.number, null, completed::incrementAndGet);
            release[0].countDown();
            waitFor(service, () -> service.activeReceives.size() == 1);
            assertEquals("另一个接收线程退出前不能改写整批历史", 2,
                    service.store.findMessage(peer.id(), message.number, false).files.size());
            assertEquals(0, completed.get());
            release[1].countDown();
            waitFor(service, () -> service.activeReceives.isEmpty() && completed.get() == 1);
            settle(service);
            assertEquals(1, completed.get());
            assertEquals(2, service.store.findMessage(peer.id(), message.number, false).files.size());
            for (int id = 0; id < 2; id++) {
                assertEquals("已保存", service.progress(peer.id(), message.number, id, false).state);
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
}
