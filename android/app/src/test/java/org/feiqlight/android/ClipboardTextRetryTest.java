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

            LanNode.Peer deletedPeer = local.peers().stream()
                    .filter(peer -> peer.endpoint.getPort() == busy.port()).findFirst().orElseThrow();
            service.store.peer(deletedPeer);
            java.util.concurrent.atomic.AtomicBoolean removed = new java.util.concurrent.atomic.AtomicBoolean();
            service.receivedFiles.removeConversation(deletedPeer.id(), false, true, removed::set);
            waitFor(removed::get);
            assertFalse("删除联系人后同步设置未关闭", sync.enabled(deletedPeer));
            assertFalse(service.getSharedPreferences("settings", 0).getStringSet("clipboard_sync_peers",
                    java.util.Collections.emptySet()).contains(deletedPeer.deviceId + "|" + deletedPeer.fingerprint));
            sync.acceptText("删除后复制", 105, true);
            waitFor(() -> successes.get() == 2 && idle(sync));
            assertEquals("仍向已删除联系人发送", 2, attempts.get());

            // 旧设置或迟到连接携带的是新 Peer，授权仍须读取隐藏状态。
            java.util.Set<String> old = new java.util.HashSet<>(service.getSharedPreferences("settings", 0)
                    .getStringSet("clipboard_sync_peers", java.util.Collections.emptySet()));
            old.add(deletedPeer.deviceId + "|" + deletedPeer.fingerprint);
            assertTrue(service.getSharedPreferences("settings", 0).edit().putStringSet("clipboard_sync_peers", old).commit());
            local.clipboardSyncAllowed = sync::enabled;
            local.clipboardReceiver = service.clipboardInbox;
            LanNode.Peer reverse = busy.peers().stream()
                    .filter(peer -> peer.endpoint.getPort() == local.port()).findFirst().orElseThrow();
            assertEquals("DISABLED", LanClipboard.push(busy, reverse, "隐藏联系人推送"));
            local.allowClipboardPush = true;
            assertTrue(service.getSharedPreferences("settings", 0).edit()
                    .putBoolean("allow_lan_clipboard_push", true).commit());
            ClipboardManager clipboard = service.getSystemService(ClipboardManager.class);
            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("本机", "本机内容保留"));
            java.util.concurrent.CompletableFuture<String> received = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return LanClipboard.push(busy, reverse, "旧全局开关也不能绕过隐藏状态"); }
                catch (java.io.IOException error) { throw new java.io.UncheckedIOException(error); }
            });
            waitFor(received::isDone);
            assertEquals("REJECTED", received.get());
            assertEquals("本机内容保留", clipboard.getPrimaryClip().getItemAt(0).getText().toString());
            sync.acceptText("旧开关不能继续发送", 106, true);
            waitFor(() -> successes.get() == 3 && idle(sync));
            assertEquals(2, attempts.get());
            service.store.remove(deletedPeer.id(), false, false);
            assertTrue("解除隐藏后显式保留的开关应可用", sync.enabled(deletedPeer));
        } finally {
            service.node = null;
            controller.destroy();
        }
    }
}
