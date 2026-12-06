package org.feiqlight.android;

import android.net.Uri;
import android.os.Looper;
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

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
public final class SendPreparationRecoveryTest {
    private static final byte[] CONTENT = "切网后仍发给同一联系人 English 😀".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    private static void waitFor(ChatService service, BooleanSupplier done) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!done.getAsBoolean() && System.nanoTime() < end) {
            service.io.submit(() -> {}).get(3, TimeUnit.SECONDS);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
            Thread.sleep(10);
        }
        assertTrue("等待恢复状态超时", done.getAsBoolean());
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static final class Fixture implements AutoCloseable {
        final ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        final ChatService service = controller.get();
        final BlockingQueue<LanNode.Message> inbox = new LinkedBlockingQueue<>();
        final List<String> errors = new CopyOnWriteArrayList<>();
        final LanNode local, remote;
        final LanNode.Peer target;
        final Uri uri = Uri.parse("content://recovery-fixture/source.txt");

        Fixture() throws Exception {
            service.io.submit(() -> {}).get();
            service.getSharedPreferences("settings", 0).edit().putBoolean(ReceivedStorage.AUTO_RETRY, true)
                    .putBoolean(ReceivedStorage.AUTO, false).commit();
            service.observers.add(new ChatService.Observer() {
                public void changed() { }
                public void error(String value) { errors.add(value); }
            });
            local = new LanNode(TestPorts.chat(), true, "local", "test", "本机", "", new LanNode.Listener() {
                public void peersChanged() { service.requestPublish(); }
                public void networkReset() { service.main.post(() -> service.preparations.networkReset()); }
                public void error(String value) { }
                public void message(LanNode.Peer peer, LanNode.Message message, boolean update) {
                    service.incoming(peer, message, update);
                }
            });
            remote = new LanNode(TestPorts.chat(), true, "remote", "test", "同一联系人", "", new LanNode.Listener() {
                public void peersChanged() { }
                public void error(String value) { }
                public void message(LanNode.Peer peer, LanNode.Message message, boolean update) {
                    if (!message.outgoing && !update) inbox.add(message);
                }
            });
            TlsFilePeer.enable(local);
            TlsFilePeer.enable(remote);
            local.setDeviceId("1".repeat(32));
            remote.setDeviceId("2".repeat(32));
            service.node = local;
            local.start();
            target = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + TestPorts.chat()),
                    "remote", "test", "同一联系人", "");
            target.deviceId = "2".repeat(32);
            target.fingerprint = remote.security().fingerprint;
            local.security().ensureTrusted(target.deviceId, target.fingerprint, target.name);
            remote.security().ensureTrusted("1".repeat(32), local.security().fingerprint, "本机");
            Shadows.shadowOf(service.getContentResolver()).registerInputStream(uri, new ByteArrayInputStream(CONTENT));
        }

        void enqueue() { service.sendFiles(target, Collections.singletonList(uri)); }

        void switchNetwork() throws Exception {
            Object discovery = field(local, "discovery");
            Method switchNetwork = discovery.getClass().getDeclaredMethod("switchNetwork", Object.class);
            switchNetwork.setAccessible(true);
            switchNetwork.invoke(discovery, "another-loopback-network");
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }

        void online() throws Exception {
            remote.start();
            local.probe(LanNode.endpoint("127.0.0.1:" + remote.port()));
            waitFor(service, () -> local.peers().stream().anyMatch(p -> p.online && "2".repeat(32).equals(p.deviceId)));
        }

        @Override public void close() {
            controller.destroy();
            local.close();
            remote.close();
        }
    }

    @Test public void offlineSwitchAndNewAddressSendOneFileWithoutReselecting() throws Exception {
        try (Fixture f = new Fixture()) {
            f.enqueue();
            assertEquals("等待上线自动发送", f.service.preparing(f.target.id()).get(0).state);
            assertFalse(f.service.busy());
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

    @Test public void switchingWhileVerifyingResumesWithoutTrustErrorOrDuplicate() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            Field connector = LanNode.class.getDeclaredField("peerConnector");
            connector.setAccessible(true);
            Object original = connector.get(f.local);
            CountDownLatch entered = new CountDownLatch(1);
            connector.set(f.local, Proxy.newProxyInstance(LanNode.class.getClassLoader(),
                    new Class<?>[] {connector.getType()}, (proxy, method, args) -> {
                        Socket socket = (Socket) args[0];
                        entered.countDown();
                        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                        while (!socket.isClosed() && System.nanoTime() < end) Thread.sleep(10);
                        if (!socket.isClosed()) throw new AssertionError("切网未关闭旧拨号");
                        throw new IOException("网络连接已中断");
                    }));
            try {
                f.enqueue();
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                f.switchNetwork();
            } finally {
                connector.set(f.local, original);
            }
            f.local.probe(LanNode.endpoint("127.0.0.1:" + f.remote.port()));
            waitFor(f.service, () -> f.inbox.size() == 1 && f.service.preparing(f.target.id()).isEmpty());
            assertEquals(1, f.service.store.history(f.target.id()).size());
            assertTrue("切网被误报为失败：" + f.errors, f.errors.isEmpty());
        }
    }

    @Test public void disabledRetryAndRevokedTrustDoNotResume() throws Exception {
        for (boolean revoke : new boolean[] {false, true}) try (Fixture f = new Fixture()) {
            f.enqueue();
            if (revoke) f.local.forgetSecurity(f.target);
            else f.service.getSharedPreferences("settings", 0).edit()
                    .putBoolean(ReceivedStorage.AUTO_RETRY, false).commit();
            f.service.preparations.startNext();
            waitFor(f.service, () -> f.service.preparing(f.target.id()).isEmpty());
            f.online();
            assertNull(f.inbox.poll(250, TimeUnit.MILLISECONDS));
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
                    item.verifying = true;
                    failed.countDown();
                    throw new IOException("模拟旧任务网络中断");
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

    @Test public void changedIdentityOnOriginalPeerCannotRetargetWaitingBatch() throws Exception {
        try (Fixture f = new Fixture()) {
            f.enqueue();
            SendPreparationQueue.Preparation saved = f.service.preparing(f.target.id()).get(0);
            String expected = saved.target.fingerprint;
            f.target.deviceId = "f".repeat(32);
            f.target.fingerprint = "e".repeat(64);
            f.target.endpoint = LanNode.endpoint("127.0.0.1:" + TestPorts.chat());
            assertEquals(expected, saved.target.fingerprint);
            f.switchNetwork();
            f.online();
            waitFor(f.service, () -> !f.inbox.isEmpty());
            assertEquals(1, f.inbox.size());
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
                f.enqueue();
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
}
