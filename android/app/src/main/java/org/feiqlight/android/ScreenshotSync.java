package org.feiqlight.android;

import android.Manifest;
import android.app.KeyguardManager;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.feiqlight.android.core.LanClipboard;
import org.feiqlight.android.core.LanNode;

/** 只读取本次激活后新增的截图，权限意愿与监听运行状态分别维护。 */
final class ScreenshotSync implements AutoCloseable {
    static final String KEY = "clipboard_screenshot_sync";
    static final int REQUEST = 7392;
    enum Permission { FULL, PARTIAL, DENIED }

    private final ChatService service;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "feiq-screenshot-sync");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean closed;
    private volatile Session session;
    private String failure;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (closed) return;
            stateChanged();
            service.main.postDelayed(this, 1000);
        }
    };
    private final ContentObserver observer;

    private static final class Session {
        final LanNode node;
        final int epoch;
        final long enabledAt;
        final Set<Long> processed = new LinkedHashSet<>();
        final Map<Long, Integer> pending = new LinkedHashMap<>();
        long baseline;
        ScheduledFuture<?> query;

        Session(LanNode node) {
            this.node = node;
            epoch = node.transportEpoch();
            enabledAt = System.currentTimeMillis() / 1000L;
        }
    }

    ScreenshotSync(ChatService service) {
        this.service = service;
        observer = new ContentObserver(service.main) {
            @Override public void onChange(boolean selfChange) {
                onChange(selfChange, null);
            }

            @Override public void onChange(boolean selfChange, Uri uri) {
                stateChanged();
                Session current = session;
                if (current != null) schedule(current, 350);
            }
        };
    }

    void start() { service.main.post(tick); }

    static Permission permissionState(Context context) {
        return permissionState(Build.VERSION.SDK_INT,
                context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                        == PackageManager.PERMISSION_GRANTED,
                Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES)
                        == PackageManager.PERMISSION_GRANTED,
                Build.VERSION.SDK_INT >= 34 && context.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                        == PackageManager.PERMISSION_GRANTED);
    }

    static Permission permissionState(int sdk, boolean storage, boolean images, boolean partial) {
        if (sdk <= 32 ? storage : images) return Permission.FULL;
        return sdk >= 34 && partial ? Permission.PARTIAL : Permission.DENIED;
    }

    static String[] requestedPermissions() {
        if (Build.VERSION.SDK_INT >= 34) return new String[]{
            Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        };
        return new String[]{Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE};
    }

    private SharedPreferences prefs() { return service.getSharedPreferences("settings", 0); }
    boolean enabled() { return prefs().getBoolean(KEY, false); }

    void setEnabled(boolean enabled) throws IOException {
        if (enabled && permissionState(service) != Permission.FULL) {
            throw new IOException("自动同步新截图需要允许访问所有照片");
        }
        SharedPreferences prefs = prefs();
        boolean existed = prefs.contains(KEY);
        boolean previous = prefs.getBoolean(KEY, false);
        if (!prefs.edit().putBoolean(KEY, enabled).commit()) {
            SharedPreferences.Editor rollback = prefs.edit();
            if (existed) rollback.putBoolean(KEY, previous);
            else rollback.remove(KEY);
            if (!rollback.commit()) Log.e("FeiQ", "截图同步设置写盘失败，运行时已恢复原值");
            throw new IOException("截图同步开关未保存，已恢复原设置，请检查存储空间");
        }
        failure = null;
        stateChanged();
    }

    boolean locked() {
        KeyguardManager keyguard = service.getSystemService(KeyguardManager.class);
        return keyguard != null && keyguard.isKeyguardLocked();
    }

    private boolean permitted() {
        return !closed && !service.stopped && !service.disconnecting && enabled()
                && permissionState(service) == Permission.FULL
                && service.clipboardSync.anyEnabled() && service.node != null && service.online();
    }

    boolean active() {
        Session current = session;
        return current != null && current(current);
    }

    private boolean current(Session expected) {
        return session == expected && permitted() && !locked()
                && service.node == expected.node && expected.node.transportEpoch() == expected.epoch;
    }

    String status() {
        if (!enabled()) return "已关闭";
        Permission permission = permissionState(service);
        if (permission == Permission.PARTIAL) return "仅授予部分照片权限，请改为允许访问所有照片";
        if (permission != Permission.FULL) return "缺少照片读取权限，点击重新授权";
        if (!service.clipboardSync.anyEnabled()) return "请先为联系人开启剪贴板同步";
        if (!service.online() || service.disconnecting) return "等待连接 Wi-Fi、热点或以太网";
        if (locked()) return "锁屏期间暂停同步";
        if (failure != null) return failure;
        return active() ? "正在监听新增截图" : "正在准备截图监听";
    }

    void stateChanged() {
        Session previous = session;
        boolean ready = permitted() && !locked();
        if (previous != null && (!ready || service.node != previous.node
                || previous.node.transportEpoch() != previous.epoch)) {
            suspend();
        }
        if (!ready || session != null || failure != null) return;
        Session created = new Session(service.node);
        session = created;
        try {
            service.getContentResolver().registerContentObserver(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer);
            worker.execute(() -> {
                try {
                    if (!current(created)) return;
                    // 第一条查询先于防抖查询执行；重连、解锁后重新建基线，旧相册不会补发。
                    ContentResolver resolver = service.getContentResolver();
                    try (Cursor cursor = resolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                            new String[]{MediaStore.Images.Media._ID}, null, null, "_id DESC")) {
                        if (cursor == null) throw new IOException("无法读取相册索引");
                        if (cursor.moveToFirst()) created.baseline = cursor.getLong(0);
                    }
                } catch (IOException | RuntimeException error) {
                    failed(created, error);
                }
            });
        } catch (RuntimeException error) {
            failed(created, error);
        }
    }

    void suspend() {
        Session previous = session;
        session = null;
        if (previous == null) return;
        service.getContentResolver().unregisterContentObserver(observer);
        synchronized (previous) {
            if (previous.query != null) previous.query.cancel(false);
        }
    }

    private void schedule(Session expected, long delay) {
        synchronized (expected) {
            if (!current(expected)) return;
            if (expected.query != null) expected.query.cancel(false);
            expected.query = worker.schedule(() -> scan(expected), delay, TimeUnit.MILLISECONDS);
        }
    }

    static String[] projection(int sdk) {
        if (sdk >= 29) return new String[]{"_id", "_display_name", "relative_path", "date_added", "_size", "is_pending"};
        return new String[]{"_id", "_display_name", "_data", "date_added", "_size"};
    }

    static boolean screenshotPath(String path, String name) {
        String folder = (path == null ? "" : path).replace('\\', '/').toLowerCase(Locale.ROOT);
        String file = (name == null ? "" : name).toLowerCase(Locale.ROOT);
        if (folder.contains("download/feiq")) return false;
        if (folder.contains("screenshots") || folder.contains("截屏") || folder.contains("截图")) return true;
        boolean pictures = folder.contains("pictures/") || folder.contains("dcim/");
        return pictures && (file.startsWith("screenshot") || file.startsWith("截屏") || file.startsWith("screen_shot"));
    }

    private void scan(Session expected) {
        if (!current(expected)) return;
        boolean retry = false;
        try (Cursor cursor = service.getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection(Build.VERSION.SDK_INT), "date_added >= ?",
                new String[]{Long.toString(expected.enabledAt - 1)}, "_id DESC")) {
            if (cursor == null) throw new IOException("无法读取相册索引");
            int count = 0;
            while (current(expected) && count++ < 5 && cursor.moveToNext()) {
                long id = cursor.getLong(0);
                long added = cursor.getLong(3);
                long now = System.currentTimeMillis() / 1000L;
                if (id <= expected.baseline || expected.processed.contains(id) || added < expected.enabledAt
                        || now - added > 30 || added > now + 1 || !screenshotPath(cursor.getString(2), cursor.getString(1))) {
                    continue;
                }
                if (Build.VERSION.SDK_INT >= 29 && cursor.getInt(5) != 0) {
                    int attempts = expected.pending.getOrDefault(id, 0);
                    if (attempts < 3) {
                        expected.pending.put(id, attempts + 1);
                        while (expected.pending.size() > 64) {
                            expected.pending.remove(expected.pending.keySet().iterator().next());
                        }
                        retry = true;
                    }
                    continue;
                }
                expected.pending.remove(id);
                expected.processed.add(id);
                while (expected.processed.size() > 64) expected.processed.remove(expected.processed.iterator().next());
                expected.pending.keySet().removeIf(value -> value <= expected.baseline);
                if (cursor.getLong(4) > LanClipboard.MAX_IMAGE_BYTES) {
                    report(expected, "新截图超过 8 MiB，请用文件发送");
                    continue;
                }
                Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                try {
                    int revision = service.clipboardSync.revision();
                    byte[] png = ClipboardImage.read(service.getContentResolver(), uri);
                    service.main.post(() -> {
                        if (current(expected) && revision == service.clipboardSync.revision()) {
                            service.clipboardSync.acceptScreenshotImage(png, id);
                        }
                    });
                } catch (IOException invalid) {
                    report(expected, "新截图未同步：" + invalid.getMessage());
                }
            }
        } catch (IOException | RuntimeException error) {
            failed(expected, error);
        }
        if (retry) schedule(expected, 500);
    }

    private void report(Session expected, String message) {
        service.main.post(() -> {
            if (current(expected)) service.clipboardSync.reportStatus(message);
        });
    }

    private void failed(Session expected, Exception error) {
        service.main.post(() -> {
            if (session != expected) return;
            failure = permissionState(service) == Permission.FULL
                    ? "截图监听暂不可用，请关闭后重新开启：" + error.getMessage() : null;
            suspend();
        });
    }

    @Override public void close() {
        closed = true;
        suspend();
        service.main.removeCallbacks(tick);
        worker.shutdownNow();
    }
}
