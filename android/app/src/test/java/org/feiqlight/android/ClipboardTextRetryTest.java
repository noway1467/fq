package org.feiqlight.android;

import android.content.ClipboardManager;
import android.os.Looper;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.LanClipboard;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.TlsFilePeer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class ClipboardTextRetryTest {
    private static final LanNode.Listener QUIET = new LanNode.Listener() {
        public void peersChanged() { }
        public void error(String text) { }
        public void message(LanNode.Peer peer, LanNode.Message message, boolean update) { }
    };

    private static void waitFor(BooleanSupplier condition) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < until) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30));
            Thread.sleep(10);
        }
        assertTrue("等待剪贴板同步超时", condition.getAsBoolean());
    }

    private static boolean idle(ClipboardSync sync) {
        try {
            Field busy = ClipboardSync.class.getDeclaredField("busy");
            busy.setAccessible(true);
            return !busy.getBoolean(sync);
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
    }

    @Test public void newCopyRetriesOnlyFailedPeerAndSnapshotsNeverEcho() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        AtomicInteger attempts = new AtomicInteger(), successes = new AtomicInteger();
        try (LanNode local = new LanNode(TestPorts.chat(), true, "text-local", "test", "本机", "", QUIET);
             LanNode busy = new LanNode(TestPorts.chat(), true, "text-busy", "test", "忙碌", "", QUIET);
             LanNode ready = new LanNode(TestPorts.chat(), true, "text-ready", "test", "成功", "", QUIET)) {
            service.io.submit(() -> {}).get();
            for (LanNode node : new LanNode[] {local, busy, ready}) {
                TlsFilePeer.enable(node);
                node.start();
            }
            local.probe(LanNode.endpoint("127.0.0.1:" + busy.port()));
            local.probe(LanNode.endpoint("127.0.0.1:" + ready.port()));
            waitFor(() -> local.peers().size() == 2);
            service.node = local;
            service.getSystemService(ClipboardManager.class).clearPrimaryClip();
            for (LanNode.Peer peer : local.peers()) {
                local.verifyPeer(peer);
                service.clipboardSync.setEnabled(peer, true);
            }
            busy.allowClipboardPush = ready.allowClipboardPush = true;
            busy.clipboardReceiver = new LanClipboard.Receiver() {
                public String receive(LanNode.Peer peer, String text, BooleanSupplier authorized) {
                    return attempts.incrementAndGet() == 1 ? "BUSY" : "OK";
                }
            };
            ready.clipboardReceiver = new LanClipboard.Receiver() {
                public String receive(LanNode.Peer peer, String text, BooleanSupplier authorized) {
                    successes.incrementAndGet();
                    return "OK";
                }
            };
            ClipboardSync sync = service.clipboardSync;
            String text = "同一段中文 English 😀";
            sync.acceptText(text, 100, false);
            waitFor(() -> attempts.get() == 1 && successes.get() == 1 && idle(sync));
            for (int i = 0; i < 4; i++) sync.acceptText(text, 100, false);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
            assertEquals("同一后台快照不能再次推送", 1, attempts.get());
            sync.acceptText(null, 0, true);
            sync.acceptText(text, 101, false);
            waitFor(() -> attempts.get() == 2 && idle(sync));
            sync.acceptText(text, 102, true);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
            assertEquals(2, attempts.get());
            assertEquals("已确认的设备不能重复收到内容", 1, successes.get());
            sync.received("远端内容");
            sync.acceptText("", 0, true);
            sync.acceptText("远端内容", 103, true);
            sync.acceptText("远端内容", 104, false);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
            assertEquals("远端写入不能回传", 2, attempts.get());
        } finally {
            service.node = null;
            controller.destroy();
        }
    }
}
