package org.feiqlight.android;

import android.net.Uri;
import android.os.Looper;
import android.os.SystemClock;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.widget.TextView;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.net.Socket;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.junit.Assert.*;

import static org.feiqlight.android.SendPreparationRecoveryTest.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
public final class SendPreparationCaptureTest {
    @Test public void temporaryImagesAndTextSurviveGrantLossAndTwoNetworkChanges() throws Exception {
        try (Fixture f = new Fixture(); TlsInbox other = new TlsInbox()) {
            f.target.endpoint = LanNode.endpoint("127.0.0.1:" + f.local.port());
            java.util.concurrent.atomic.AtomicInteger released = new java.util.concurrent.atomic.AtomicInteger();
            assertTrue(f.service.sendKeyboardImage(f.target, f.uri, "image/png", released::incrementAndGet));
            waitFor(f.service, () -> released.get() == 1 && !f.service.busy());
            f.target.endpoint = other.peer.endpoint;
            f.enqueue();
            SendPreparationQueue.Preparation captured = f.service.preparing(f.target.id()).get(0);
            Uri preview = captured.previews.get(f.uri);
            assertNotNull(preview);
            assertThrows(UnsupportedOperationException.class, () -> captured.previews.put(f.uri, f.uri));
            assertEquals(preview, f.service.preparations.captureWorker.submit(
                    () -> captured.previews.get(f.uri)).get(3, TimeUnit.SECONDS));
            f.service.send(f.target, "图文同时等待", ok -> assertTrue(ok));
            f.canRead = false;
            waitFor(f.service, () -> f.service.store.history(f.target.id()).size() == 1);
            assertEquals(2, f.service.preparing(f.target.id()).size());
            assertTrue(f.service.preparing(f.target.id()).stream().allMatch(item -> item.attempts == 0));
            assertEquals(2 * CONTENT.length, f.service.preparations.capturedBytes.get());
            f.switchNetwork();
            f.switchNetwork();
            f.online();
            waitFor(f.service, () -> f.inbox.size() == 3 && f.service.preparing(f.target.id()).isEmpty());
            Set<Long> packets = new HashSet<>();
            int images = 0;
            for (LanNode.Message message : f.inbox) {
                assertTrue(packets.add(message.number));
                if (message.files.isEmpty()) assertEquals("图文同时等待", message.text);
                else {
                    File saved = new File(f.service.getFilesDir(), "verified-" + images++);
                    f.remote.receiveFile(f.remote.peers().get(0), message.number, message.files.get(0), saved,
                            new LanNode.Transfer(), null);
                    assertArrayEquals(CONTENT, Files.readAllBytes(saved.toPath()));
                }
            }
            assertEquals(2, images);
            assertNull(other.sender);
            assertTrue(f.errors.toString(), f.errors.isEmpty());
            assertEquals(0, f.service.preparations.capturedBytes.get());
        }
    }

    @Test public void lostGrantIsActionableAndNoticeEndsWithPageNetworkOrNewTask() throws Exception {
        try (Fixture f = new Fixture()) {
            f.service.active(f.target.id());
            f.canRead = false;
            f.enqueue();
            waitFor(f.service, () -> f.service.transferStatus().contains("重新选择")
                    && f.service.preparing(f.target.id()).get(0).phase == SendPreparationQueue.Phase.DRAFT);
            assertEquals(1, f.service.preparations.drafts.load().size());
            assertEquals(0, f.service.directory("offers").list().length);
            f.service.transfers.dismissOutcome();
            assertEquals("", f.service.transferStatus());
            long oldPage = f.service.transfers.dismissOutcome();
            f.service.active("");
            f.service.active("其他联系人");
            f.service.transfers.completeOutcome(oldPage, f.target.id(), "迟到的失败");
            assertEquals("", f.service.transferStatus());
            f.service.active(f.target.id());
            f.enqueue();
            waitFor(f.service, () -> !f.service.transferStatus().isEmpty());
            f.switchNetwork();
            assertEquals("", f.service.transferStatus());
            f.enqueue();
            waitFor(f.service, () -> !f.service.transferStatus().isEmpty());
            f.service.send(f.target, "下一条正常消息", ok -> assertTrue(ok));
            assertEquals("", f.service.transferStatus());
        }
    }

    @Test public void unavailableNodeAndCommitInSameEpochCanDeferButLocalFailuresStop() throws Exception {
        try (Fixture f = new Fixture()) {
            SendPreparationQueue.Preparation p = new SendPreparationQueue.Preparation(f.service, f.target, "图片", 1);
            Field available = LanNode.class.getDeclaredField("networkAvailable");
            available.setAccessible(true);
            available.setBoolean(f.local, false);
            IOException unavailable = assertThrows(IOException.class, f.service::requireNode);
            assertTrue(f.service.preparations.recovery.defer(p, unavailable));
            available.setBoolean(f.local, true);
            Field udp = LanNode.class.getDeclaredField("udp");
            udp.setAccessible(true);
            Object socket = udp.get(f.local);
            try {
                udp.set(f.local, null);
                LanNode.Transfer task = new LanNode.Transfer();
                assertTrue(f.service.preparations.recovery.defer(p,
                        assertThrows(IOException.class, () -> f.local.awaitSendSlot(task))));
                File image = new File(f.service.getFilesDir(), "recovery-source.txt");
                assertTrue(f.service.preparations.recovery.defer(p, assertThrows(IOException.class,
                        () -> f.local.sendFiles(f.target, Collections.singletonList(image), Collections.emptyMap(), task))));
            } finally { udp.set(f.local, socket); }
            assertFalse(f.service.preparations.recovery.defer(p, new SecureIdentity.TrustException("证书拒绝")));
            assertFalse(f.service.preparations.recovery.defer(p, new FileNotFoundException()));
            p.submitted = 1;
            assertFalse(f.service.preparations.recovery.defer(p, unavailable));
        }
    }

    @Test public void offlineQuotaAndCancellationReleaseUnpublishedBytesAndGrants() throws Exception {
        try (Fixture f = new Fixture()) {
            long occupied = SendDocumentBatch.CAPTURE_LIMIT - CONTENT.length + 1;
            f.service.preparations.capturedBytes.set(occupied);
            f.enqueue();
            waitFor(f.service, () -> f.service.preparing(f.target.id()).get(0).phase == SendPreparationQueue.Phase.DRAFT);
            assertEquals(1, f.service.preparations.drafts.load().size());
            f.service.cancelPreparation(f.service.preparing(f.target.id()).get(0).id);
            assertTrue(f.service.preparing(f.target.id()).isEmpty());
            assertTrue(f.errors.toString(), f.errors.stream().anyMatch(value -> value.contains("1 GiB")));
            assertEquals(occupied, f.service.preparations.capturedBytes.get());
            assertEquals(0, f.service.directory("offers").list().length);
            f.service.preparations.capturedBytes.set(0);
            CountDownLatch release = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicInteger grants = new java.util.concurrent.atomic.AtomicInteger();
            f.service.preparations.captureWorker.submit(() -> { release.await(); return null; });
            try {
                assertTrue(f.service.sendKeyboardImage(f.target, f.uri, "image/png", grants::incrementAndGet));
                String id = f.service.preparing(f.target.id()).get(0).id;
                f.service.cancelPreparation(id);
                f.service.cancelPreparation(id);
                assertEquals(1, grants.get());
            } finally { release.countDown(); }
            waitFor(f.service, () -> f.service.preparations.preparing.isEmpty());
            assertEquals(0, f.service.preparations.capturedBytes.get());
            assertEquals(0, f.service.directory("offers").list().length);
            assertEquals(1, grants.get());
        }
    }

    @Test public void canceledWaitingBatchNeverResumes() throws Exception {
        try (Fixture f = new Fixture()) {
            f.enqueue();
            f.service.cancelPreparation(f.service.preparing(f.target.id()).get(0).id);
            f.switchNetwork();
            f.online();
            waitFor(f.service, () -> f.service.preparing(f.target.id()).isEmpty());
            assertNull(f.inbox.poll(250, TimeUnit.MILLISECONDS));
        }
    }

    @Test public void cancelingExhaustedHeadStartsNextBatchForSameContact() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            f.service.busy.set(true);
            f.enqueue();
            f.enqueue();
            SendPreparationQueue.Preparation first = f.service.preparing(f.target.id()).get(0);
            first.attempts = 4;
            f.service.busy.set(false);
            assertTrue(f.service.preparations.startNext());
            assertEquals("等待再次上线重试", first.state);
            waitFor(f.service, () -> f.inbox.size() == 1 && f.service.preparing(f.target.id()).size() == 1);
            f.service.cancelPreparation(first.id);
            waitFor(f.service, () -> f.inbox.size() == 1 && f.service.preparing(f.target.id()).isEmpty());
            assertEquals(1, f.inbox.size());
            assertTrue(f.errors.isEmpty());
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w320dp-h640dp-xhdpi")
    public void waitingCardRendersAndCancelsInBothThemes() throws Exception {
        for (boolean dark : new boolean[] {false, true}) try (Fixture f = new Fixture()) {
            f.service.getSharedPreferences("settings", 0).edit()
                    .putBoolean("auto_connect", false).putBoolean("connection_enabled", false)
                    .putBoolean("follow_system_theme", false).putBoolean("dark_mode", dark).commit();
            f.service.store.peer(f.target);
            Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                    new ComponentName(f.service, ChatService.class), f.service.onBind(new Intent()));
            try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity = controller.get();
                activity.open(f.target.id());
                f.service.send(f.target, "离线文本 😀", ok -> assertTrue(ok));
                f.enqueue();
                waitFor(f.service, () -> activity.messages.findViewWithTag("preparation-cancel") != null);
                for (int turn = 0; turn < 3; turn++) {
                    View previous = activity.messages.findViewWithTag("preparation-cancel");
                    activity.open("");
                    assertTrue(activity.preparationRows.isEmpty());
                    activity.open(f.target.id());
                    waitFor(f.service, () -> activity.messages.findViewWithTag("preparation-cancel") != null);
                    assertNotSame(previous, activity.messages.findViewWithTag("preparation-cancel"));
                    activity.rerenderPreservingState();
                    waitFor(f.service, () -> activity.messages.findViewWithTag("preparation-cancel") != null);
                }
                for (int i = 0; i < 8; i++) {
                    f.service.io.submit(() -> {}).get(3, TimeUnit.SECONDS);
                    f.service.archive.submit(() -> {}).get(3, TimeUnit.SECONDS);
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
                }
                View decor = activity.getWindow().getDecorView();
                decor.measure(View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY));
                decor.layout(0, 0, 640, 1280);
                TextView status = decor.findViewWithTag("preparation-status");
                assertNotNull(status);
                assertEquals("等待上线自动发送", status.getText().toString());
                assertEquals(0, status.getLayout().getEllipsisCount(0));
                Bitmap bitmap = Bitmap.createBitmap(640, 1280, Bitmap.Config.ARGB_8888);
                decor.draw(new Canvas(bitmap));
                File preview = new File(System.getProperty("feiq.previewDir"), "android-waiting-" + dark + ".png");
                try (FileOutputStream output = new FileOutputStream(preview)) {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output));
                } finally {
                    bitmap.recycle();
                }
                assertTrue(decor.findViewWithTag("preparation-cancel").performClick());
                waitFor(f.service, () -> f.service.preparing(f.target.id()).isEmpty());
                assertTrue(f.inbox.isEmpty());
            }
        }
    }
    @Test public void offlineSwitchAndNewAddressSendOneFileWithoutReselecting() throws Exception {
        try (Fixture f = new Fixture()) {
            f.enqueue();
            assertEquals("等待上线自动发送", f.service.preparing(f.target.id()).get(0).state);
            assertFalse(f.service.busy());
            assertFalse("离线等待不能安排周期性唤醒", (boolean) field(f.service.preparations.recovery, "scheduled"));
            assertTrue(f.service.store.history(f.target.id()).isEmpty());
            f.switchNetwork();
            assertEquals(1, f.service.preparing(f.target.id()).size());
            f.online();
            waitFor(f.service, () -> !f.inbox.isEmpty() && f.service.preparing(f.target.id()).isEmpty());
            LanNode.Message message = f.inbox.remove();
            File saved = new File(f.service.getFilesDir(), "received.txt");
            f.remote.receiveFile(f.remote.peers().get(0), message.number, message.files.get(0),
                    saved, new LanNode.Transfer(), null);
            assertArrayEquals(CONTENT, Files.readAllBytes(saved.toPath()));
            f.service.preparations.startNext();
            assertNull("恢复后重复发送", f.inbox.poll(250, TimeUnit.MILLISECONDS));
            assertTrue("切网不应报告信任已撤销：" + f.errors, f.errors.isEmpty());
        }
    }

    @Test public void newerTransferDoesNotDiscardDeferredBatchBeforeMainCallback() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            SendPreparationQueue.Preparation item =
                    new SendPreparationQueue.Preparation(f.service, f.target, "待恢复批次", 1);
            f.service.preparations.preparing.add(item);
            CountDownLatch failed = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger cleanups = new java.util.concurrent.atomic.AtomicInteger();
            f.service.transferJob(task -> {
                if (runs.incrementAndGet() == 1) {
                    failed.countDown();
                    throw new LanNode.TransportUnavailableException("模拟旧任务网络中断");
                }
            }, () -> {
                cleanups.incrementAndGet();
                f.service.preparations.preparing.remove(item);
            }, "完成", "取消", true, item);
            assertTrue(failed.await(3, TimeUnit.SECONDS));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (f.service.busy.get() && System.nanoTime() < end) Thread.sleep(10);
            assertFalse(f.service.busy.get());
            // 模拟主线程处理旧完成回调前，用户已启动另一任务而改变了代次。
            f.service.transferEpoch.incrementAndGet();
            waitFor(f.service, () -> runs.get() == 2 && cleanups.get() == 1);
            assertTrue(f.service.preparing(f.target.id()).isEmpty());
        }
    }
}
