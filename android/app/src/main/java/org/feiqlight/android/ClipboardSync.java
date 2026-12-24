package org.feiqlight.android;

import android.app.KeyguardManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentUris;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.SystemClock;
import android.widget.Toast;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.LanClipboard;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.SecureIdentity;

/** 同步意愿按证书保存，内容只暂存在内存；网络发送不占用发现和文件队列。 */
final class ClipboardSync implements AutoCloseable {
    private final ChatService service;
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private final Set<String> attempted = new HashSet<>();
    private final Set<String> delivered = new HashSet<>();
    private Set<String> online = new HashSet<>();
    private LanNode previousNode;
    private ClipboardManager clipboard;
    private String lastHash;
    private String pending;
    private byte[] pendingImage;
    private boolean pendingScreenshot;
    private String lastImageSource;
    private volatile Uri receivedImageUri;
    private boolean lastReceivedImage;
    private boolean lastReceivedText;
    private long lastTextTimestamp;
    private long expires;
    private volatile int revision;
    private volatile boolean closed;
    private boolean busy;
    private String latestStatus = "尚无同步记录";
    private String offlineHash;
    private final long restoredAt = System.currentTimeMillis();
    private boolean restoring = true;
    private boolean baselineRead;
    private String baselineHash;
    private final Set<Long> mediaImages = new LinkedHashSet<>();
    private final Set<Long> screenshotImages = new LinkedHashSet<>();
    private final ClipboardManager.OnPrimaryClipChangedListener listener = () -> readCurrent(true);
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (closed) return;
            sendPending();
            service.main.postDelayed(this, 1000);
        }
    };

    ClipboardSync(ChatService service) {
        this.service = service;
    }

    void start() {
        clipboard = service.getSystemService(ClipboardManager.class);
        if (clipboard != null) clipboard.addPrimaryClipChangedListener(listener);
        service.main.post(tick);
    }

    private SharedPreferences prefs() {
        return service.getSharedPreferences("settings", 0);
    }

    private static String key(LanNode.Peer peer) {
        return peer.deviceId + "|" + peer.fingerprint;
    }

    boolean enabled(LanNode.Peer peer) {
        return peer != null
                && peer.deviceId != null
                && peer.fingerprint != null
                && prefs().getStringSet("clipboard_sync_peers", Collections.emptySet()).contains(key(peer))
                && !hidden(peer);
    }

    boolean hidden(LanNode.Peer peer) {
        if (peer.deviceId == null || peer.fingerprint == null) return false;
        // 接收连接构造的是新 Peer，必须按证书查持久化联系人，不能依赖当前页的会话快照。
        try (Cursor row = service.store.getReadableDatabase().rawQuery(
                "SELECT 1 FROM peers WHERE device_id=? AND fingerprint=? AND hidden=1 LIMIT 1",
                new String[] {peer.deviceId, peer.fingerprint})) {
            return row.moveToFirst();
        }
    }

    boolean anyEnabled() {
        return !prefs().getStringSet("clipboard_sync_peers", Collections.emptySet()).isEmpty();
    }

    void setEnabled(LanNode.Peer peer, boolean enabled) throws IOException {
        LanNode node = service.node;
        if (enabled && (node == null || !node.isPeerTrusted(peer))) {
            throw new IOException("请先连接并与此设备完成配对，再开启同步");
        }
        Set<String> previous = new HashSet<>(
                prefs().getStringSet("clipboard_sync_peers", Collections.emptySet()));
        Set<String> peers = new HashSet<>(previous);
        if (enabled) peers.add(key(peer));
        else peers.remove(key(peer));
        if (!prefs().edit().putStringSet("clipboard_sync_peers", peers).commit()) {
            // commit 先改内存再写磁盘；失败也必须恢复内存授权，不能让错误提示留下新授权。
            boolean restored = prefs().edit().putStringSet("clipboard_sync_peers", previous).commit();
            throw new IOException(restored
                    ? "同步开关保存失败，已恢复原设置"
                    : "同步开关保存失败，已恢复本次开关；请检查存储空间后重试");
        }
        revision++;
        pending = null;
        pendingImage = null;
        attempted.clear();
        delivered.clear();
        lastHash = null;
        lastImageSource = null;
        receivedImageUri = null;
        lastReceivedImage = false;
        lastReceivedText = false;
        lastTextTimestamp = 0;
        if (enabled) {
            restoring = false;
            baselineHash = null;
        }
        if (!enabled) service.shizukuClipboard.suspend();
        service.backgroundSettingsChanged();
        service.shizukuClipboard.stateChanged();
        if (node != null) service.startService(new Intent(service, ChatService.class));
        if (enabled) readCurrent();
    }

    void received(String text) {
        restoring = false;
        baselineHash = null;
        lastHash = "text:" + SecureIdentity.hash(text.getBytes(StandardCharsets.UTF_8));
        lastReceivedText = true;
        lastTextTimestamp = 0;
        lastReceivedImage = false;
        pending = null;
        pendingImage = null;
        lastImageSource = null;
        receivedImageUri = null;
        revision++;
        attempted.clear();
        delivered.clear();
    }

    void receivedImage(byte[] png, Uri uri) {
        restoring = false;
        baselineHash = null;
        lastHash = "image:" + SecureIdentity.hash(png);
        lastReceivedImage = true;
        pending = null;
        pendingImage = null;
        receivedImageUri = uri;
        lastImageSource = null;
        revision++;
        attempted.clear();
        delivered.clear();
    }

    int revision() {
        return revision;
    }

    boolean isReceivedImageUri(Uri uri) {
        return uri != null && uri.equals(receivedImageUri);
    }

    void cancelPending() {
        pending = null;
        pendingImage = null;
        revision++;
        attempted.clear();
        // Shizuku 重连或暂时暂停不能让同一图片再次覆盖已成功的设备。
    }

    void readCurrent() {
        readCurrent(false);
    }

    private void readCurrent(boolean copyEvent) {
        if (closed || clipboard == null || !anyEnabled() || !service.clipboardForeground()) return;
        KeyguardManager keyguard = service.getSystemService(KeyguardManager.class);
        if (keyguard != null && keyguard.isKeyguardLocked()) return;
        try {
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null) {
                acceptsSnapshot(0, null, null);
                acceptText(null);
                return;
            }
            Uri uri = clip.getItemCount() > 0 ? clip.getItemAt(0).getUri() : null;
            CharSequence value = clip.getItemCount() > 0 ? clip.getItemAt(0).getText() : null;
            String text = value == null ? null : value.toString();
            if (!acceptsSnapshot(clip.getDescription().getTimestamp(), text, uri)) return;
            if (uri != null && clip.getDescription().hasMimeType("image/*")) {
                if (isReceivedImageUri(uri)) return;
                String source = uri + "|" + clip.getDescription().getTimestamp();
                if (source.equals(lastImageSource)) return;
                lastImageSource = source;
                if (!claimClipboardImage(uri)) return;
                pending = null;
                pendingImage = null;
                revision++;
                attempted.clear();
                int version = revision;
                sender.execute(() -> {
                    if (closed || revision != version) return;
                    try {
                        byte[] image = ClipboardImage.read(service.getContentResolver(), uri);
                        service.main.post(() -> {
                            if (!closed && revision == version) acceptImage(image);
                        });
                    } catch (IOException | SecurityException invalid) {
                        service.main.post(() -> {
                            if (!closed && revision == version) {
                                lastHash = null;
                                cancelPending();
                                reportStatus("剪贴板图片未同步：" + invalid.getMessage());
                            }
                        });
                    }
                });
                return;
            }
            acceptText(text, clip.getDescription().getTimestamp(), copyEvent);
        } catch (SecurityException unavailable) {
            // 返回拥有焦点的应用窗口后再次检查。
        }
    }

    boolean acceptsSnapshot(long timestamp, String text, Uri uri) {
        if (!restoring) return true;
        // 服务重建不能把系统里残留的内容当作新复制；不把正文或摘要写入配置。
        if (timestamp > 0) {
            if (timestamp <= restoredAt) return false;
        } else {
            // 未提供时间戳的系统先建立内容基线，再接受后续变化。
            String value = uri == null ? "text:" + Objects.toString(text, "") : "uri:" + uri;
            String hash = SecureIdentity.hash(value.getBytes(StandardCharsets.UTF_8));
            if (!baselineRead) {
                baselineRead = true;
                baselineHash = hash;
                return false;
            }
            if (Objects.equals(baselineHash, hash)) return false;
        }
        restoring = false;
        baselineHash = null;
        return true;
    }

    void acceptText(String text) {
        acceptText(text, 0, true);
    }

    void acceptText(String text, long timestamp, boolean copyEvent) {
        if (closed || !anyEnabled()) return;
        try {
            if (text == null || text.isEmpty()) {
                // 空快照撤销待发内容，但不能抹掉已接收或已确认的证据。
                if (pending != null || pendingImage != null || lastImageSource != null) {
                    lastImageSource = null;
                    cancelPending();
                }
                return;
            }
            String hash = "text:" + SecureIdentity.hash(text.getBytes(StandardCharsets.UTF_8));
            boolean newCopy = timestamp > 0 ? timestamp != lastTextTimestamp : copyEvent;
            lastTextTimestamp = timestamp;
            if (Objects.equals(lastHash, hash)) {
                if (lastReceivedText || !newCopy) return;
                LanClipboard.encode(text);
                attempted.clear();
                pending = text;
                pendingImage = null;
                expires = SystemClock.elapsedRealtime() + 60000;
                sendPending();
                return;
            }
            lastHash = hash;
            lastReceivedText = false;
            lastReceivedImage = false;
            pending = null;
            pendingImage = null;
            lastImageSource = null;
            receivedImageUri = null;
            revision++;
            attempted.clear();
            delivered.clear();
            LanClipboard.encode(text);
            pending = text;
            expires = SystemClock.elapsedRealtime() + 60000;
            sendPending();
        } catch (IOException invalid) {
            reportStatus("剪贴板未同步：" + invalid.getMessage());
        }
    }

    void acceptImage(byte[] png) {
        acceptImage(png, false);
    }

    private void acceptImage(byte[] png, boolean screenshot) {
        if (closed || !anyEnabled()) return;
        try {
            LanClipboard.image(png);
            String hash = "image:" + SecureIdentity.hash(png);
            if (hash.equals(lastHash)) {
                // 保留已成功设备，只让本机再次复制触发未确认项的重试。
                if (lastReceivedImage) return;
                attempted.clear();
                pending = null;
                pendingImage = png;
                pendingScreenshot = screenshot;
                expires = SystemClock.elapsedRealtime() + 60000;
                sendPending();
                return;
            }
            lastHash = hash;
            lastReceivedImage = false;
            receivedImageUri = null;
            pending = null;
            pendingImage = png;
            pendingScreenshot = screenshot;
            revision++;
            attempted.clear();
            delivered.clear();
            expires = SystemClock.elapsedRealtime() + 60000;
            sendPending();
        } catch (IOException invalid) {
            cancelPending();
            reportStatus("剪贴板图片未同步：" + invalid.getMessage());
        }
    }

    void rejectImage(String source, String reason) {
        String key = "shizuku:" + source;
        if (key.equals(lastImageSource)) return;
        lastImageSource = key;
        lastHash = null;
        cancelPending();
        reportStatus("剪贴板图片未同步：" + reason);
    }

    String status() { return latestStatus; }

    void reportStatus(String message) {
        latestStatus = message;
        if (service.clipboardForeground()) Toast.makeText(service, I18n.dynamic(message), Toast.LENGTH_LONG).show();
    }

    static long mediaId(Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme()) || !"media".equals(uri.getAuthority())) return -1;
        List<String> path = uri.getPathSegments();
        if (path.size() != 4 || !path.get(0).startsWith("external")
                || !"images".equals(path.get(1)) || !"media".equals(path.get(2))) return -1;
        try {
            return ContentUris.parseId(uri);
        } catch (NumberFormatException invalid) {
            return -1;
        }
    }

    private static void remember(Set<Long> ids, long id) {
        ids.add(id);
        while (ids.size() > 64) ids.remove(ids.iterator().next());
    }

    boolean claimClipboardImage(Uri uri) {
        long id = mediaId(uri);
        if (id < 0) return true;
        remember(mediaImages, id);
        // 相册先到时只吞掉随后的自动剪贴板事件，用户之后再次复制仍可补发失败项。
        return !screenshotImages.remove(id);
    }

    void acceptScreenshotImage(byte[] png, long mediaId) {
        if (closed || !anyEnabled() || !service.screenshotSync.active()
                || mediaImages.contains(mediaId)) return;
        String hash = "image:" + SecureIdentity.hash(png);
        remember(mediaImages, mediaId);
        remember(screenshotImages, mediaId);
        if (hash.equals(lastHash)) return;
        acceptImage(png, true);
    }

    private void sendPending() {
        LanNode node = service.node;
        if (closed) return;
        if (node != previousNode) {
            attempted.clear();
            online.clear();
            previousNode = node;
        }
        if (SystemClock.elapsedRealtime() >= expires) {
            pending = null;
            pendingImage = null;
        }
        if (pending == null && pendingImage == null) return;
        if (pendingImage != null && pendingScreenshot && !service.screenshotSync.active()) return;
        if (node == null) {
            reportOffline();
            return;
        }
        List<LanNode.Peer> available = new ArrayList<>();
        Set<String> nowOnline = new HashSet<>();
        for (LanNode.Peer peer : node.peers()) {
            if (peer.online && enabled(peer) && node.isPeerTrusted(peer)) {
                available.add(peer);
                nowOnline.add(key(peer));
                if (!online.contains(key(peer))) {
                    attempted.removeIf(value -> value.startsWith(key(peer) + "|"));
                }
            }
        }
        online = nowOnline;
        if (available.isEmpty()) reportOffline();
        else offlineHash = null;
        if (busy) return;
        String text = pending;
        byte[] image = pendingImage;
        boolean screenshot = image != null && pendingScreenshot;
        String sentHash = lastHash;
        int version = revision;
        int epoch = node.transportEpoch();
        List<LanNode.Peer> peers = new ArrayList<>();
        for (LanNode.Peer peer : available) {
            if (!delivered.contains(key(peer)) && attempted.add(key(peer) + "|" + epoch)) {
                peers.add(peer);
            }
        }
        if (peers.isEmpty()) return;
        busy = true;
        sender.execute(() -> {
            try {
                for (LanNode.Peer peer : peers) {
                    BooleanSupplier current = () -> !closed
                            && revision == version
                            && node == service.node
                            && epoch == node.transportEpoch()
                            && SystemClock.elapsedRealtime() < expires
                            && (!screenshot || service.screenshotSync.active())
                            && enabled(peer);
                    if (!current.getAsBoolean()) break;
                    try {
                        String result = image == null
                                ? LanClipboard.push(node, peer, text, current)
                                : LanClipboard.pushImage(node, peer, image, current);
                        if ("OK".equals(result) || "PENDING".equals(result)) {
                            service.main.post(() -> {
                                if (!closed && Objects.equals(lastHash, sentHash)) {
                                    delivered.add(key(peer));
                                }
                            });
                        }
                        service.main.post(() -> {
                            if (!current.getAsBoolean()) return;
                            latestStatus = peer.name + "：" + ClipboardInbox.resultText(result);
                            if (!"OK".equals(result)) reportStatus(latestStatus);
                        });
                    } catch (CancellationException canceled) {
                        break;
                    } catch (IOException failure) {
                        service.main.post(() -> {
                            if (current.getAsBoolean()) {
                                reportStatus(peer.name + " 的剪贴板未同步：" + failure.getMessage());
                            }
                        });
                    }
                }
            } finally {
                service.main.post(() -> busy = false);
            }
        });
    }

    private void reportOffline() {
        if (Objects.equals(offlineHash, lastHash)) return;
        offlineHash = lastHash;
        latestStatus = "剪贴板已暂存 1 分钟，对方上线后自动同步";
    }

    @Override
    public void close() {
        closed = true;
        revision++;
        pending = null;
        pendingImage = null;
        service.main.removeCallbacks(tick);
        if (clipboard != null) clipboard.removePrimaryClipChangedListener(listener);
        sender.shutdownNow();
    }
}
