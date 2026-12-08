package org.feiqlight.android;

import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.feiqlight.android.core.LanNode;
import rikka.shizuku.Shizuku;

/** 授权只由设置页请求；连接服务负责绑定与停止，后台结果复核内容代次和权限。 */
final class ShizukuClipboard implements AutoCloseable {
    static final String SETTING = "clipboard_shizuku";
    static final int REQUEST = 7391;
    private final ChatService service;
    private ExecutorService worker = newWorker();
    private IClipboardReader reader;
    private Shizuku.UserServiceArgs args;
    private boolean busy;
    private boolean closed;
    private ServiceConnection connection;
    private int generation;
    private long bindingSince;
    private long busySince;
    private int timedOutWorkers;
    private final List<ExecutorService> retiredWorkers = new ArrayList<>();
    private boolean recoveringWorker;
    private long retryAt;
    private int retryDelay = 1500;
    private String error;
    private String lastImageSource;
    private final Shizuku.OnBinderReceivedListener received = () -> {
        if (closed) return;
        release();
        if (!resumeWorker()) {
            recoveringWorker = true;
            stateChanged();
            return;
        }
        error = null;
        retryAt = 0;
        retryDelay = 1500;
        refresh();
    };
    private final Shizuku.OnBinderDeadListener dead;
    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (!pollingAllowed()) return;
            refresh();
            if (pollingAllowed()) service.main.postDelayed(this, 900);
        }
    };

    private static ExecutorService newWorker() {
        return Executors.newSingleThreadExecutor(job -> {
            Thread thread = new Thread(job, "feiq-clipboard-read");
            thread.setDaemon(true);
            return thread;
        });
    }

    ShizukuClipboard(ChatService service) {
        this.service = service;
        dead = () -> {
            if (closed) return;
            if (enabled()) {
                scheduleRetry("Shizuku 已断开，正在自动重连");
            } else {
                release();
                error = null;
            }
        };
    }

    void start() {
        args = new Shizuku.UserServiceArgs(new ComponentName(service, ClipboardUserService.class))
                .tag("clipboard-" + android.os.Process.myUid())
                .version(5)
                .daemon(false)
                .processNameSuffix("clipboard_reader");
        Shizuku.addBinderReceivedListener(received, service.main);
        Shizuku.addBinderDeadListener(dead, service.main);
        stateChanged();
    }

    boolean enabled() {
        return service.getSharedPreferences("settings", 0).getBoolean(SETTING, false);
    }

    private boolean pollingAllowed() {
        return !closed
                && !service.stopped
                && !service.disconnecting
                && enabled()
                && service.clipboardSync.anyEnabled();
    }

    void stateChanged() {
        service.main.removeCallbacks(poll);
        if (pollingAllowed()) service.main.post(poll);
    }

    void suspend() {
        release();
        timedOutWorkers = 0;
        error = null;
        retryAt = 0;
        retryDelay = 1500;
        stateChanged();
    }

    boolean running() {
        try {
            return Shizuku.pingBinder() && Shizuku.getVersion() >= 13;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    boolean authorized() {
        try {
            return running() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    void setEnabled(boolean enabled) throws IOException {
        if (closed) throw new IOException("连接服务已停止，请重新连接飞Q");
        SharedPreferences prefs = service.getSharedPreferences("settings", 0);
        boolean previous = enabled();
        if (!prefs.edit().putBoolean(SETTING, enabled).commit()) {
            prefs.edit().putBoolean(SETTING, previous).commit();
            throw new IOException("后台读取开关保存失败，已恢复原设置");
        }
        error = null;
        retryAt = 0;
        retryDelay = 1500;
        if (previous != enabled) timedOutWorkers = 0;
        if (!enabled) {
            service.clipboardSync.cancelPending();
            release();
        } else {
            if (!previous && !resumeWorker()) return;
            refresh();
        }
        stateChanged();
    }

    void requestPermission() {
        if (closed) throw new IllegalStateException("连接服务已停止，请重新连接飞Q");
        if (!running()) throw new IllegalStateException("请先安装并启动 Shizuku 13 或更高版本");
        if (!resumeWorker()) throw new IllegalStateException(error);
        release();
        error = null;
        retryAt = 0;
        retryDelay = 1500;
        if (authorized()) refresh();
        else Shizuku.requestPermission(REQUEST);
    }

    private boolean resumeWorker() {
        retiredWorkers.removeIf(ExecutorService::isTerminated);
        if (worker.isShutdown()) {
            if (!worker.isTerminated() || retiredWorkers.size() >= 3) {
                error = "后台读取仍无响应，请先重启 Shizuku";
                retryAt = 0;
                return false;
            }
            worker = newWorker();
        }
        timedOutWorkers = 0;
        recoveringWorker = false;
        return true;
    }

    String status() {
        if (!enabled()) return "已关闭：手机复制后返回飞Q同步";
        if (!running()) return "等待 Shizuku 启动（需要 13 或更高版本）";
        if (!authorized()) return "等待 Shizuku 授权";
        if (service.stopped || service.disconnecting || service.node == null || !service.online()) {
            return "等待飞Q连接";
        }
        if (!service.clipboardSync.anyEnabled()) return "请先在联系人菜单开启剪贴板同步";
        if (error != null) {
            if (retryAt > 0) {
                long seconds = Math.max(0, (retryAt - SystemClock.elapsedRealtime() + 999) / 1000);
                return error + "（" + seconds + " 秒后重试）";
            }
            return error;
        }
        return reader == null
                ? "正在连接后台读取服务…"
                : "已授权：后台复制可同步，锁屏时暂停";
    }

    private boolean active() {
        return !closed
                && !service.stopped
                && !service.disconnecting
                && enabled()
                && authorized()
                && service.node != null
                && service.online()
                && service.clipboardSync.anyEnabled();
    }

    private boolean unlocked() {
        KeyguardManager guard = service.getSystemService(KeyguardManager.class);
        return guard == null || !guard.isKeyguardLocked();
    }

    private void refresh() {
        if (!active()) {
            if (connection != null || reader != null) release();
            return;
        }
        if (worker.isShutdown()) {
            if (!recoveringWorker || !resumeWorker()) {
                error = "后台读取已停止，请重启 Shizuku 后点击重试";
                retryAt = 0;
                return;
            }
            error = null;
        }
        if (busy && SystemClock.elapsedRealtime() - busySince >= 5000) {
            worker.shutdownNow();
            retiredWorkers.removeIf(ExecutorService::isTerminated);
            retiredWorkers.add(worker);
            timedOutWorkers++;
            if (timedOutWorkers > 2 || retiredWorkers.size() >= 3) {
                release();
                error = "后台读取连续无响应，请重启 Shizuku 后重试";
                retryAt = 0;
                return;
            }
            worker = newWorker();
            scheduleRetry("后台读取响应超时，正在自动重连");
            return;
        }
        if (error != null) {
            if (retryAt == 0 || SystemClock.elapsedRealtime() < retryAt) return;
            error = null;
            retryAt = 0;
        }
        if (connection == null) {
            bind();
            return;
        }
        if (reader == null) {
            if (SystemClock.elapsedRealtime() - bindingSince > 15000) {
                scheduleRetry("后台读取连接超时，正在自动重连");
            }
            return;
        }
        if (!unlocked()) {
            service.clipboardSync.cancelPending();
            return;
        }
        if (busy || service.clipboardForeground()) return;
        final IClipboardReader source = reader;
        final int request = generation;
        final int revision = service.clipboardSync.revision();
        final String previousImage = lastImageSource;
        final LanNode node = service.node;
        final int transport = node.transportEpoch();
        busy = true;
        busySince = SystemClock.elapsedRealtime();
        worker.execute(() -> {
            String imageSource = null;
            try {
                Bundle content = source.readContent(previousImage);
                byte[] image = null;
                imageSource = content == null ? null : content.getString("source");
                String sourceUri = imageSource == null ? "" : imageSource.split("\\|", 2)[0];
                android.net.Uri uri = sourceUri.isEmpty() ? null : android.net.Uri.parse(sourceUri);
                ParcelFileDescriptor descriptor = content == null
                        ? null
                        : Build.VERSION.SDK_INT >= 33
                            ? content.getParcelable("image", ParcelFileDescriptor.class)
                            : content.getParcelable("image");
                if (descriptor != null) {
                    try (ParcelFileDescriptor.AutoCloseInputStream input =
                            new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
                        if (!service.clipboardSync.isReceivedImageUri(uri)) image = ClipboardImage.read(input);
                    }
                }
                byte[] png = image;
                String text = content == null ? null : content.getString("text");
                String problem = content == null ? null : content.getString("image_error");
                String resolvedSource = imageSource;
                service.main.post(() -> {
                    if (request == generation && source == reader) timedOutWorkers = 0;
                    if (request == generation
                            && source == reader
                            && active()
                            && service.node == node
                            && transport == node.transportEpoch()
                            && unlocked()
                            && revision == service.clipboardSync.revision()) {
                        if (content != null && content.getBoolean("unchanged")) return;
                        lastImageSource = resolvedSource;
                        if (service.clipboardSync.isReceivedImageUri(uri)) return;
                        long timestamp = content == null ? 0 : content.getLong("timestamp", 0);
                        if (!service.clipboardSync.acceptsSnapshot(timestamp, text, uri)) return;
                        if (problem != null) service.clipboardSync.rejectImage(resolvedSource, problem);
                        else if (png != null) {
                            if (service.clipboardSync.claimClipboardImage(uri)) {
                                service.clipboardSync.acceptImage(png);
                            }
                        }
                        else service.clipboardSync.acceptText(text, timestamp, false);
                    }
                });
            } catch (IOException invalid) {
                String failedSource = imageSource;
                service.main.post(() -> {
                    if (request == generation
                            && source == reader
                            && active()
                            && revision == service.clipboardSync.revision()) {
                        lastImageSource = failedSource;
                        service.clipboardSync.rejectImage(
                                failedSource != null ? failedSource : "decode", invalid.getMessage());
                    }
                });
            } catch (RemoteException failure) {
                Log.e("FeiQClipboard", "后台剪贴板服务断开", failure);
                service.main.post(() -> {
                    if (request == generation) scheduleRetry("后台读取服务已断开，正在自动重连");
                });
            } catch (RuntimeException failure) {
                Log.e("FeiQClipboard", "后台剪贴板读取失败", failure);
                String detail = failure instanceof IllegalStateException
                        && failure.getMessage() != null
                        && failure.getMessage().startsWith("Shizuku 无法读取")
                        ? failure.getMessage() + "，请检查 Shizuku 后点击重试"
                        : "后台读取失败，请检查 Shizuku 授权后重试";
                service.main.post(() -> {
                    if (request == generation) {
                        release();
                        error = detail;
                        retryAt = 0;
                    }
                });
            } finally {
                service.main.post(() -> {
                    if (request == generation) busy = false;
                });
            }
        });
    }

    private void bind() {
        bindingSince = SystemClock.elapsedRealtime();
        connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                if (connection != this || closed) return;
                if (!active()) {
                    release();
                    return;
                }
                IClipboardReader candidate = IClipboardReader.Stub.asInterface(binder);
                int request = generation;
                busy = true;
                busySince = SystemClock.elapsedRealtime();
                worker.execute(() -> {
                    String problem;
                    boolean disconnected = false;
                    try {
                        problem = candidate.initializationError();
                    } catch (RemoteException failure) {
                        Log.e("FeiQClipboard", "后台剪贴板连接断开", failure);
                        problem = "后台读取服务已断开，正在自动重连";
                        disconnected = true;
                    } catch (RuntimeException failure) {
                        Log.e("FeiQClipboard", "后台剪贴板连接失败", failure);
                        problem = "后台读取启动失败，请检查 Shizuku 后点击重试";
                    }
                    final String result = problem;
                    final boolean retry = disconnected;
                    service.main.post(() -> {
                        if (connection != this || request != generation || closed) return;
                        busy = false;
                        if (!active()) {
                            release();
                            return;
                        }
                        if (retry) {
                            scheduleRetry(result);
                        } else if (result != null) {
                            release();
                            error = result;
                            retryAt = 0;
                        } else {
                            reader = candidate;
                            error = null;
                            retryAt = 0;
                            retryDelay = 1500;
                        }
                    });
                });
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                if (connection != this) return;
                scheduleRetry("后台读取服务已断开，正在自动重连");
            }

            @Override
            public void onBindingDied(ComponentName name) {
                onServiceDisconnected(name);
            }

            @Override
            public void onNullBinding(ComponentName name) {
                onServiceDisconnected(name);
            }
        };
        try {
            Shizuku.bindUserService(args, connection);
        } catch (RuntimeException failure) {
            Log.e("FeiQClipboard", "后台剪贴板启动失败", failure);
            scheduleRetry("后台读取启动失败，正在自动重连");
        }
    }

    private void scheduleRetry(String detail) {
        release();
        if (closed || !enabled()) {
            error = null;
            return;
        }
        error = detail;
        retryAt = SystemClock.elapsedRealtime() + retryDelay;
        retryDelay = Math.min(retryDelay * 2, 15000);
    }

    private void release() {
        generation++;
        reader = null;
        busy = false;
        lastImageSource = null;
        ServiceConnection previous = connection;
        connection = null;
        service.clipboardSync.cancelPending();
        if (previous != null) {
            try {
                if (Shizuku.pingBinder()) Shizuku.unbindUserService(args, previous, true);
            } catch (RuntimeException failure) {
                error = "后台服务已失联，请在 Shizuku 中检查授权";
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        service.main.removeCallbacks(poll);
        release();
        Shizuku.removeBinderReceivedListener(received);
        Shizuku.removeBinderDeadListener(dead);
        worker.shutdownNow();
    }
}
