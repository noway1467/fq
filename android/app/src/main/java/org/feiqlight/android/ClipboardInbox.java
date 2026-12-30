package org.feiqlight.android;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationChannelGroup;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.widget.Toast;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.LanClipboard;
import org.feiqlight.android.core.LanNode;

final class ClipboardInbox implements LanClipboard.Receiver {
    static final String COPY = "copy-lan-clipboard";
    private final ChatService service;
    private String pendingText;
    private String pendingToken;
    private byte[] pendingImage;
    private Uri pendingImageUri;
    private BooleanSupplier pendingAuthorized;
    private long expires;

    ClipboardInbox(ChatService service) {
        this.service = service;
    }

    @Override
    public String receive(LanNode.Peer peer, String text, BooleanSupplier authorized) {
        return receive(peer, text, null, null, authorized);
    }

    @Override
    public String receiveImage(LanNode.Peer peer, byte[] png, BooleanSupplier authorized) {
        if (!authorized.getAsBoolean()) return "REJECTED";
        try {
            // 在网络工作线程验证及暂存，主线程只发布系统剪贴板 URI。
            LanClipboard.image(png);
            ClipboardImage.normalize(png);
        } catch (IOException | RuntimeException invalid) {
            return "INVALID";
        }
        try {
            Uri uri = ClipboardImageProvider.store(service, png);
            return receive(peer, null, png, uri, authorized);
        } catch (IOException | RuntimeException unavailable) {
            return "UNAVAILABLE";
        }
    }

    private String receive(
            LanNode.Peer peer, String text, byte[] image, Uri uri, BooleanSupplier authorized) {
        BooleanSupplier permitted = () -> authorized.getAsBoolean()
                && !service.clipboardSync.hidden(peer)
                && (service.getSharedPreferences("settings", 0)
                        .getBoolean("allow_lan_clipboard_push", false)
                    || service.clipboardSync.enabled(peer));
        CompletableFuture<String> completed = new CompletableFuture<>();
        AtomicInteger state = new AtomicInteger();
        service.main.post(() -> {
            if (!state.compareAndSet(0, 1)) return;
            String result = "REJECTED";
            try {
                if (permitted.getAsBoolean()) {
                    KeyguardManager keyguard = service.getSystemService(KeyguardManager.class);
                    if (keyguard != null && keyguard.isKeyguardLocked()) {
                        result = "LOCKED";
                    } else if (service.clipboardForeground() || service.clipboardSync.enabled(peer)) {
                        write(text, image, uri);
                        result = "OK";
                    } else {
                        result = notifyPending(peer, text, image, uri, permitted)
                                ? "PENDING"
                                : "NOTIFY_DISABLED";
                    }
                }
            } catch (RuntimeException unavailable) {
                result = "UNAVAILABLE";
            }
            if (!"OK".equals(result) && !"PENDING".equals(result)) discard(uri);
            completed.complete(result);
        });
        try {
            return completed.get(4, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (state.compareAndSet(0, 2)) discard(uri);
            return "UNAVAILABLE";
        } catch (ExecutionException | TimeoutException unavailable) {
            if (state.compareAndSet(0, 2)) discard(uri);
            return "UNAVAILABLE";
        }
    }

    private boolean allowed(BooleanSupplier authorized) {
        KeyguardManager keyguard = service.getSystemService(KeyguardManager.class);
        return authorized.getAsBoolean() && (keyguard == null || !keyguard.isKeyguardLocked());
    }

    private void write(String text, byte[] image, Uri uri) {
        ClipboardManager clipboard = service.getSystemService(ClipboardManager.class);
        if (clipboard == null) throw new IllegalStateException("剪贴板不可用");
        if (image == null) {
            service.clipboardSync.received(text);
            clipboard.setPrimaryClip(ClipData.newPlainText("飞Q剪贴板同步", text));
        } else {
            service.clipboardSync.receivedImage(image, uri);
            clipboard.setPrimaryClip(ClipData.newUri(service.getContentResolver(), "飞Q剪贴板图片", uri));
        }
    }

    // 保留 3 参文本重载，兼容既有通知通道回归反射测试。
    private boolean notifyPending(LanNode.Peer peer, String text, BooleanSupplier authorized) {
        return notifyPending(peer, text, null, null, authorized);
    }

    private boolean notifyPending(
            LanNode.Peer peer, String text, byte[] image, Uri uri, BooleanSupplier authorized) {
        NotificationManager manager = service.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        NotificationChannel channel = manager.getNotificationChannel("messages");
        if (channel == null || channel.getImportance() == NotificationManager.IMPORTANCE_NONE) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= 28 && channel.getGroup() != null) {
            NotificationChannelGroup group = manager.getNotificationChannelGroup(channel.getGroup());
            if (group != null && group.isBlocked()) return false;
        }
        if (Build.VERSION.SDK_INT >= 33
                && service.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        clear();
        pendingText = text;
        pendingImage = image;
        pendingImageUri = uri;
        pendingAuthorized = authorized;
        pendingToken = UUID.randomUUID().toString();
        expires = SystemClock.elapsedRealtime() + 60000;
        String token = pendingToken;
        Intent intent = new Intent(service, MainActivity.class)
                .setAction(COPY)
                .putExtra("clipboard_token", token);
        PendingIntent open = PendingIntent.getActivity(
                service, 43, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        manager.notify(
                43,
                new Notification.Builder(service, "messages")
                        .setSmallIcon(R.drawable.ic_notify)
                        .setContentTitle(I18n.dynamic(peer.name + " 推送了剪贴板" + (image == null ? "文本" : "图片")))
                        .setContentText(I18n.t("点击复制到剪贴板，1 分钟内有效"))
                        .setVisibility(Notification.VISIBILITY_PRIVATE)
                        .setContentIntent(open)
                        .setAutoCancel(true)
                        .build());
        service.main.postDelayed(() -> {
            if (token.equals(pendingToken)) clear();
        }, 60000);
        return true;
    }

    void copyPending(Intent intent) {
        if (intent == null || !COPY.equals(intent.getAction())) return;
        String token = intent.getStringExtra("clipboard_token");
        intent.setAction(null);
        intent.removeExtra("clipboard_token");
        try {
            if (token == null
                    || !token.equals(pendingToken)
                    || SystemClock.elapsedRealtime() >= expires
                    || pendingAuthorized == null
                    || !allowed(pendingAuthorized)) {
                Toast.makeText(
                        service, I18n.t("推送已过期或接收权限已关闭，请让对方重新推送"), Toast.LENGTH_SHORT).show();
                return;
            }
            write(pendingText, pendingImage, pendingImageUri);
            pendingImageUri = null;
            Toast.makeText(service, I18n.t("已复制到剪贴板"), Toast.LENGTH_SHORT).show();
        } catch (RuntimeException unavailable) {
            Toast.makeText(service, I18n.t("剪贴板不可用，请稍后重新推送"), Toast.LENGTH_SHORT).show();
        } finally {
            if (token != null && token.equals(pendingToken)) clear();
        }
    }

    void clear() {
        discard(pendingImageUri);
        pendingImageUri = null;
        pendingImage = null;
        pendingText = null;
        pendingToken = null;
        pendingAuthorized = null;
        NotificationManager manager = service.getSystemService(NotificationManager.class);
        if (manager != null) manager.cancel(43);
    }

    private void discard(Uri uri) {
        if (uri == null) return;
        service.queue(() -> {
            try {
                ClipboardImageProvider.discard(service, uri);
            } catch (IOException unavailable) {
                service.showError("图片剪贴板暂存未清理：" + unavailable.getMessage());
            }
        });
    }

    static String resultText(String result) {
        if ("OK".equals(result)) return "已写入对方剪贴板";
        if ("PENDING".equals(result)) return "对方应用在后台，已通知对方点击复制";
        if ("DISABLED".equals(result)) return "对方未开启与你的剪贴板同步";
        if ("BUSY".equals(result)) return "对方传输繁忙，请稍后重新复制";
        if ("LOCKED".equals(result)) return "对方设备已锁屏，解锁后再复制即可同步";
        if ("NOTIFY_DISABLED".equals(result)) return "对方未允许飞Q通知，无法在后台接收剪贴板";
        if ("INVALID".equals(result)) return "剪贴板内容格式无效或超过限制";
        if ("UNAVAILABLE".equals(result)) return "对方剪贴板暂不可用，请稍后重试";
        return "对方未写入剪贴板，请确认未锁屏且剪贴板可用";
    }
}
