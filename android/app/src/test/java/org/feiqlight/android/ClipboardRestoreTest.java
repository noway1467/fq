package org.feiqlight.android;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.net.Uri;
import android.os.Looper;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.LanClipboard;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.TlsFilePeer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;

@RunWith(org.robolectric.RobolectricTestRunner.class)
@Config(sdk = 35, shadows = ShizukuClipboardTest.ShizukuApi.class, instrumentedPackages = {"rikka.shizuku"})
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class ClipboardRestoreTest {
    private static final LanNode.Listener QUIET = new LanNode.Listener() {
        public void peersChanged() { }
        public void error(String text) { }
        public void message(LanNode.Peer peer, LanNode.Message message, boolean update) { }
    };

    private static void pump(int milliseconds) throws Exception {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds);
        while (System.nanoTime() < until) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30));
            Thread.sleep(10);
        }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!condition.getAsBoolean() && System.nanoTime() < until) pump(20);
        assertTrue("等待真实回环投递超时", condition.getAsBoolean());
    }

    @Test public void restoredTextWaitsForNewCopy() throws Exception { verify(false, false); }
    @Test public void restoredImageWaitsForNewCopy() throws Exception { verify(true, false); }
    @Test public void restoredShizukuTextWaitsForNewCopy() throws Exception { verify(false, true); }
    @Test public void restoredShizukuImageWaitsForNewCopy() throws Exception { verify(true, true); }

    @Test public void disablingOnePeerDoesNotForgetUnknownTimestampBaseline() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        try {
            ClipboardSync sync = controller.get().clipboardSync;
            assertFalse(sync.acceptsSnapshot(0, "旧文本", null));
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:43135"), "peer", "test", "甲", "");
            sync.setEnabled(peer, false);
            assertFalse(sync.acceptsSnapshot(0, "旧文本", null));
            assertTrue(sync.acceptsSnapshot(0, "新文本", null));
        } finally { controller.destroy(); }
    }

    private static void timestamp(ClipboardManager clipboard, long timestamp) {
        // Robolectric 4.16 的 ShadowClipboardManager 使用 uptime，真机使用 Unix 时间戳。
        org.robolectric.util.ReflectionHelpers.callInstanceMethod(clipboard.getPrimaryClip().getDescription(),
                "setTimestamp", org.robolectric.util.ReflectionHelpers.ClassParameter.from(long.class, timestamp));
    }

    private void verify(boolean image, boolean background) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        ClipboardManager clipboard = context.getSystemService(ClipboardManager.class);
        context.getSharedPreferences("settings", 0).edit().clear().putBoolean("auto_connect", false).commit();
        ClipboardImageProvider provider = Robolectric.buildContentProvider(ClipboardImageProvider.class).create().get();
        ShadowContentResolver.registerProviderInternal(context.getPackageName() + ".clipboard", provider);
        byte[] oldImage = image ? ClipboardImageTest.png(0xff224466) : null;
        byte[] newImage = image ? ClipboardImageTest.png(0xff668822) : null;
        Uri oldUri = image ? ClipboardImageProvider.store(context, oldImage) : null;
        clipboard.setPrimaryClip(image ? ClipData.newUri(context.getContentResolver(), "旧图片", oldUri)
                : ClipData.newPlainText("旧文本", "进程重建前的旧剪贴板"));
        timestamp(clipboard, System.currentTimeMillis() - 1);
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        List<String> texts = new CopyOnWriteArrayList<>();
        List<byte[]> images = new CopyOnWriteArrayList<>();
        try (LanNode sender = new LanNode(TestPorts.chat(), true, "restore-a", "test", "甲", "", QUIET);
                LanNode receiver = new LanNode(TestPorts.chat(), true, "restore-b", "test", "乙", "", QUIET)) {
            service.io.submit(() -> { }).get();
            TlsFilePeer.enable(sender);
            TlsFilePeer.enable(receiver);
            sender.start();
            receiver.start();
            sender.probe(LanNode.endpoint("127.0.0.1:" + receiver.port()));
            await(() -> !sender.peers().isEmpty() && !receiver.peers().isEmpty());
            LanNode.Peer peer = sender.peers().get(0);
            sender.verifyPeer(peer);
            service.node = sender;
            service.getSharedPreferences("settings", 0).edit().putStringSet("clipboard_sync_peers",
                    Collections.singleton(peer.deviceId + "|" + peer.fingerprint)).commit();
            receiver.allowClipboardPush = true;
            receiver.clipboardReceiver = new LanClipboard.Receiver() {
                public String receive(LanNode.Peer from, String text, BooleanSupplier authorized) {
                    if (!authorized.getAsBoolean()) return "REJECTED";
                    texts.add(text);
                    return "OK";
                }
                public String receiveImage(LanNode.Peer from, byte[] png, BooleanSupplier authorized) {
                    if (!authorized.getAsBoolean()) return "REJECTED";
                    images.add(png);
                    return "OK";
                }
            };
            Uri[] currentImage = {oldUri};
            ShizukuClipboardTest.Reader reader = new ShizukuClipboardTest.Reader() {
                @Override public android.os.Bundle readContent(String previous) throws android.os.RemoteException {
                    if (!image) return super.readContent(previous);
                    reads++;
                    android.os.Bundle result = new android.os.Bundle();
                    String source = currentImage[0] + "|0";
                    result.putString("source", source);
                    if (source.equals(previous)) result.putBoolean("unchanged", true);
                    else {
                        try { result.putParcelable("image", provider.openFile(currentImage[0], "r")); }
                        catch (java.io.IOException failure) { throw new IllegalStateException(failure); }
                    }
                    return result;
                }
            };
            if (background) {
                ShizukuClipboardTest.ShizukuApi.running = true;
                ShizukuClipboardTest.ShizukuApi.authorized = true;
                reader.text = "进程重建前的旧剪贴板";
                service.shizukuClipboard.setEnabled(true);
                ShizukuClipboardTest.ShizukuApi.connection.onServiceConnected(
                        new ComponentName(service, ClipboardUserService.class), reader);
                await(() -> reader.reads > 0);
            } else {
                service.observe(new ChatService.Observer() {
                    public void changed() { }
                    public void error(String text) { }
                    public boolean foreground() { return true; }
                });
                service.clipboardSync.readCurrent();
            }
            pump(450);
            assertTrue("恢复后自动投递了旧文本", texts.isEmpty());
            assertTrue("恢复后自动投递了旧图片", images.isEmpty());
            if (background && image) currentImage[0] = ClipboardImageProvider.store(context, newImage);
            else if (background) reader.text = "恢复后新复制的文本";
            else if (image) {
                Uri fresh = ClipboardImageProvider.store(context, newImage);
                clipboard.setPrimaryClip(ClipData.newUri(context.getContentResolver(), "新图片", fresh));
                timestamp(clipboard, System.currentTimeMillis() + 1);
                service.clipboardSync.readCurrent();
            } else {
                clipboard.setPrimaryClip(ClipData.newPlainText("新文本", "恢复后新复制的文本"));
                timestamp(clipboard, System.currentTimeMillis() + 1);
                service.clipboardSync.readCurrent();
            }
            await(() -> image ? images.size() == 1 : texts.size() == 1);
            if (image) assertArrayEquals(newImage, images.get(0));
            else assertEquals("恢复后新复制的文本", texts.get(0));
        } finally {
            service.node = null;
            controller.destroy();
        }
    }
}
