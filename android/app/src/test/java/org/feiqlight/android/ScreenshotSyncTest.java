package org.feiqlight.android;

import android.Manifest;
import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.LanClipboard;
import org.feiqlight.android.core.TlsFilePeer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowContentResolver;
import org.robolectric.shadows.ShadowToast;
import static org.junit.Assert.*;

@RunWith(org.robolectric.RobolectricTestRunner.class)
@Config(sdk = 35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
public class ScreenshotSyncTest {
    private ServiceController<ChatService> controller;
    private ChatService service;
    private Gallery gallery;
    private SharedPreferences prefs;
    private static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;

    public static final class Gallery extends ContentProvider {
        final List<Map<String, Object>> rows = new ArrayList<>();
        volatile int reads;
        volatile int queries;
        volatile String[] columns;
        volatile String sort;
        File image;

        @Override public boolean onCreate() { return true; }
        @Override public String getType(Uri uri) { return "image/png"; }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String where, String[] args) { return 0; }
        @Override public int delete(Uri uri, String where, String[] args) { return 0; }

        @Override public synchronized Cursor query(Uri uri, String[] projection, String selection,
                String[] args, String sortOrder) {
            columns = projection;
            sort = sortOrder;
            MatrixCursor cursor = new MatrixCursor(projection);
            rows.sort(Comparator.comparingLong(row -> -(Long) row.get("_id")));
            for (Map<String, Object> row : rows) {
                Object[] values = new Object[projection.length];
                for (int i = 0; i < values.length; i++) values[i] = row.get(projection[i]);
                cursor.addRow(values);
            }
            queries++;
            return cursor;
        }

        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            reads++;
            return ParcelFileDescriptor.open(image, ParcelFileDescriptor.MODE_READ_ONLY);
        }

        synchronized Map<String, Object> add(long id, long time, String path, String name, long size, int pending) {
            Map<String, Object> row = new HashMap<>();
            row.put("_id", id);
            row.put("date_added", time);
            row.put("relative_path", path);
            row.put("_data", "/storage/emulated/0/" + path + name);
            row.put("_display_name", name);
            row.put("_size", size);
            row.put("is_pending", pending);
            rows.add(row);
            return row;
        }
    }

    @Before public void setup() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        // 先完成 Robolectric 原生库冷加载；服务队列的等待时间不包含解压宿主字库。
        byte[] fixture = ClipboardImageTest.png(0xff8833aa);
        context.getSharedPreferences("settings", 0).edit().clear()
                .putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        controller = Robolectric.buildService(ChatService.class).create();
        service = controller.get();
        service.io.submit(() -> { }).get(5, TimeUnit.SECONDS);
        prefs = service.getSharedPreferences("settings", 0);
        android.content.pm.ProviderInfo provider = new android.content.pm.ProviderInfo();
        provider.authority = "media";
        gallery = Robolectric.buildContentProvider(Gallery.class).create(provider).get();
        ShadowContentResolver.registerProviderInternal("media", gallery);
        gallery.image = new File(service.getCacheDir(), "screenshot-fixture.png");
        Files.write(gallery.image.toPath(), fixture);
        service.node = new LanNode(TestPorts.chat(), true, "screenshots", "test", "合成截图", "",
                new LanNode.Listener() {
                    public void peersChanged() { }
                    public void error(String text) { }
                    public void message(LanNode.Peer peer, LanNode.Message message, boolean update) { }
                });
        Field available = LanNode.class.getDeclaredField("networkAvailable");
        available.setAccessible(true);
        available.setBoolean(service.node, true);
        prefs.edit().putStringSet("clipboard_sync_peers", Collections.singleton("fixture|trusted")).commit();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    @After public void close() {
        CollaborationTest.FailingCommitEditor.failures = 0;
        controller.destroy();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private void settle() throws Exception {
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        ((ExecutorService) field(service.screenshotSync, "worker")).submit(() -> { }).get(5, TimeUnit.SECONDS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void waitFor(BooleanSupplier ready) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6);
        while (!ready.getAsBoolean() && System.nanoTime() < end) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(20);
        }
        assertTrue("截图处理超时；queries=" + gallery.queries + " reads=" + gallery.reads
                + " status=" + service.screenshotSync.status() + " latest=" + service.clipboardSync.status(),
                ready.getAsBoolean());
    }

    private void enable() throws Exception {
        service.screenshotSync.setEnabled(true);
        settle();
        assertTrue(service.screenshotSync.active());
    }

    private long now() { return System.currentTimeMillis() / 1000L; }
    private void changed() { service.getContentResolver().notifyChange(IMAGES, null); }
    private int notices() { return Shadows.shadowOf(service.getContentResolver()).getContentObservers(IMAGES).size(); }

    @Test public void defaultsSaveRestartAndUnrelatedSettingsPreserveIntent() throws Exception {
        assertFalse(service.screenshotSync.enabled());
        enable();
        try (ScreenshotSync reopened = new ScreenshotSync(service)) {
            assertTrue(reopened.enabled());
        }
        prefs.edit().putBoolean("keep_background", false).commit();
        assertTrue(service.screenshotSync.enabled());
        service.screenshotSync.setEnabled(false);
        assertFalse(service.screenshotSync.active());
        assertEquals(0, notices());
    }

    @Test @Config(shadows = CollaborationTest.FailingCommitEditor.class)
    public void failedCommitRestoresOnlyOwnKeyIncludingMissingKey() throws Exception {
        for (boolean existed : new boolean[]{false, true}) {
            if (existed) prefs.edit().putBoolean(ScreenshotSync.KEY, false).commit();
            else prefs.edit().remove(ScreenshotSync.KEY).commit();
            prefs.edit().putString("name", "其他设置保持").commit();
            CollaborationTest.FailingCommitEditor.failures = 1;
            assertThrows(IOException.class, () -> service.screenshotSync.setEnabled(true));
            assertEquals(existed, prefs.contains(ScreenshotSync.KEY));
            assertFalse(service.screenshotSync.enabled());
            assertEquals("其他设置保持", prefs.getString("name", ""));
            assertEquals(0, notices());
        }
    }

    @Test public void newScreenshotSameSecondPassesButHistoryOldAndOwnDownloadsDoNot() throws Exception {
        gallery.add(100, now(), "Pictures/Screenshots/", "Screenshot-old.png", 100, 0);
        enable();
        gallery.add(101, now() - 31, "Pictures/Screenshots/", "Screenshot-stale.png", 100, 0);
        gallery.add(102, now(), "Download/FeiQ/Screenshots/", "Screenshot-received.png", 100, 0);
        gallery.add(103, now(), "Pictures/Camera/", "photo.png", 100, 0);
        gallery.add(104, now(), "Pictures/Screenshots/", "Screenshot-new.png", 100, 0);
        changed();
        waitFor(() -> gallery.reads == 1);
        settle();
        assertNotNull(field(service.clipboardSync, "pendingImage"));
        int queries = gallery.queries;
        changed();
        waitFor(() -> gallery.queries > queries);
        assertEquals(1, gallery.reads);
        assertEquals("_id DESC", gallery.sort);
    }

    @Test public void pendingMediaRetriesAfterCommitAndOversizeIsReportedOnlyOnce() throws Exception {
        enable();
        Map<String, Object> row = gallery.add(1, now(), "Pictures/Screenshots/", "Screenshot.png", 100, 1);
        int before = gallery.queries;
        changed();
        waitFor(() -> gallery.queries > before);
        assertEquals(0, gallery.reads);
        synchronized (gallery) { row.put("is_pending", 0); }
        waitFor(() -> gallery.reads == 1);
        settle();
        gallery.add(2, now(), "DCIM/", "Screenshot-big.png", 8388609L, 0);
        changed();
        waitFor(() -> service.clipboardSync.status().contains("超过 8 MiB"));
        int handled = gallery.queries;
        service.clipboardSync.reportStatus("后来的状态");
        changed();
        waitFor(() -> gallery.queries > handled);
        assertEquals("后来的状态", service.clipboardSync.status());
        assertEquals(1, gallery.reads);
        assertNull("后台不能弹 Toast", ShadowToast.getTextOfLatestToast());
    }

    @Test public void mediaAndClipboardDeduplicateWithoutCancelingInFlightAttempt() throws Exception {
        enable();
        byte[] png = Files.readAllBytes(gallery.image.toPath());
        service.clipboardSync.acceptImage(png);
        @SuppressWarnings("unchecked") Set<String> attempted = (Set<String>) field(service.clipboardSync, "attempted");
        attempted.add("inflight");
        int revision = service.clipboardSync.revision();
        service.clipboardSync.acceptScreenshotImage(png, 30);
        assertEquals(revision, service.clipboardSync.revision());
        assertTrue(attempted.contains("inflight"));
        @SuppressWarnings("unchecked") Set<String> delivered = (Set<String>) field(service.clipboardSync, "delivered");
        delivered.add("already-confirmed");
        service.clipboardSync.cancelPending();
        service.clipboardSync.acceptImage(png);
        assertTrue(delivered.contains("already-confirmed"));
        Uri uri = ContentUris.withAppendedId(IMAGES, 30);
        assertFalse(service.clipboardSync.claimClipboardImage(uri));
        assertTrue(service.clipboardSync.claimClipboardImage(uri));
        service.clipboardSync.receivedImage(png, Uri.parse("content://received/image"));
        revision = service.clipboardSync.revision();
        service.clipboardSync.acceptScreenshotImage(png, 31);
        assertEquals(revision, service.clipboardSync.revision());
        assertNull(field(service.clipboardSync, "pendingImage"));
    }

    @Test public void actualTlsScreenshotAndClipboardDeliverImageOnlyOnce() throws Exception {
        LanNode original = service.node;
        original.close();
        LanNode.Listener quiet = new LanNode.Listener() {
            public void peersChanged() { }
            public void error(String text) { }
            public void message(LanNode.Peer peer, LanNode.Message message, boolean update) { }
        };
        java.util.concurrent.atomic.AtomicInteger delivered = new java.util.concurrent.atomic.AtomicInteger();
        try (LanNode sender = new LanNode(TestPorts.chat(), true, "capture", "test", "截图发送", "", quiet);
                LanNode receiver = new LanNode(TestPorts.chat(), true, "paste", "test", "截图接收", "", quiet)) {
            TlsFilePeer.enable(sender);
            TlsFilePeer.enable(receiver);
            sender.start();
            receiver.start();
            sender.probe(LanNode.endpoint("127.0.0.1:" + receiver.port()));
            waitFor(() -> sender.peers().size() == 1);
            LanNode.Peer peer = sender.peers().get(0);
            sender.verifyPeer(peer);
            service.node = sender;
            service.clipboardSync.setEnabled(peer, true);
            receiver.allowClipboardPush = true;
            receiver.clipboardReceiver = new LanClipboard.Receiver() {
                public String receive(LanNode.Peer source, String text, BooleanSupplier authorized) { return "OK"; }
                public String receiveImage(LanNode.Peer source, byte[] png, BooleanSupplier authorized) {
                    assertTrue(authorized.getAsBoolean());
                    delivered.incrementAndGet();
                    return "OK";
                }
            };
            enable();
            gallery.add(1, now(), "Pictures/Screenshots/", "Screenshot-tls.png", 100, 0);
            changed();
            waitFor(() -> delivered.get() == 1);
            settle();
            Uri uri = ContentUris.withAppendedId(IMAGES, 1);
            service.observe(new ChatService.Observer() {
                public void changed() { }
                public void error(String text) { }
                public boolean foreground() { return true; }
            });
            service.getSystemService(ClipboardManager.class).setPrimaryClip(
                    ClipData.newUri(service.getContentResolver(), "同一截图", uri));
            service.clipboardSync.readCurrent();
            ((ExecutorService) field(service.clipboardSync, "sender")).submit(() -> { }).get(5, TimeUnit.SECONDS);
            settle();
            assertEquals(1, delivered.get());
        } finally {
            service.node = null;
        }
    }

    @Test public void permissionRevocationPartialGrantLockAndDisconnectStopObserverWithoutErasingIntent()
            throws Exception {
        enable();
        assertEquals(1, notices());
        Context context = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES);
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
        service.screenshotSync.stateChanged();
        assertEquals(0, notices());
        assertTrue(service.screenshotSync.enabled());
        assertTrue(service.screenshotSync.status().contains("部分照片"));
        assertThrows(IOException.class, () -> service.screenshotSync.setEnabled(true));
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
        assertTrue(service.screenshotSync.status().contains("缺少"));
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES);
        service.screenshotSync.stateChanged();
        settle();
        KeyguardManager keyguard = service.getSystemService(KeyguardManager.class);
        Shadows.shadowOf(keyguard).setKeyguardLocked(true);
        gallery.add(1, now(), "Pictures/Screenshots/", "Screenshot-locked.png", 100, 0);
        changed();
        settle();
        assertEquals(0, gallery.reads);
        assertEquals(0, notices());
        Shadows.shadowOf(keyguard).setKeyguardLocked(false);
        service.screenshotSync.stateChanged();
        settle();
        service.disconnecting = true;
        service.screenshotSync.stateChanged();
        assertEquals(0, notices());
        assertTrue(service.screenshotSync.enabled());
    }

    @Test @Config(sdk = 26) public void oldAndroidProjectionUsesDataAndNoPendingColumn() throws Exception {
        enable();
        gallery.add(1, now(), "Pictures/Screenshots/", "Screenshot.png", 100, 0);
        changed();
        waitFor(() -> gallery.reads == 1);
        assertTrue(Arrays.asList(gallery.columns).contains("_data"));
        assertFalse(Arrays.asList(gallery.columns).contains("relative_path"));
        assertFalse(Arrays.asList(gallery.columns).contains("is_pending"));
    }

    @Test public void permissionApiBranchesAndScreenshotPathsAreExact() {
        assertEquals(ScreenshotSync.Permission.FULL, ScreenshotSync.permissionState(32, true, false, false));
        assertEquals(ScreenshotSync.Permission.DENIED, ScreenshotSync.permissionState(33, true, false, true));
        assertEquals(ScreenshotSync.Permission.FULL, ScreenshotSync.permissionState(33, false, true, false));
        assertEquals(ScreenshotSync.Permission.PARTIAL, ScreenshotSync.permissionState(34, false, false, true));
        assertTrue(ScreenshotSync.screenshotPath("DCIM/", "screen_shot-1.png"));
        assertTrue(ScreenshotSync.screenshotPath("Pictures/截图/", "中文.png"));
        assertFalse(ScreenshotSync.screenshotPath("Download\\FeiQ\\截图", "Screenshot.png"));
        assertFalse(ScreenshotSync.screenshotPath("Download/", "Screenshot.png"));
    }
}
