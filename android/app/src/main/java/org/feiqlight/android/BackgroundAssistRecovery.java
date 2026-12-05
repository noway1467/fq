package org.feiqlight.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.util.Log;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import rikka.shizuku.Shizuku;

/** 辅助恢复有授权、意愿、代次及次数门禁，临时 UserService 用完立即释放。 */
final class BackgroundAssistRecovery implements AutoCloseable {
    private final BackgroundRuntime runtime;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Shizuku.UserServiceArgs args;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(job -> {
        Thread thread = new Thread(job, "feiq-assist-restore");
        thread.setDaemon(true);
        return thread;
    });
    private final Runnable retry = () -> request(false);
    private final Runnable checkPermission = new Runnable() {
        @Override public void run() {
            if (!busy) return;
            if (!runtime.allowed() || !available()) {
                cancel();
                error = "后台辅助恢复已停止，请检查常驻开关和 Shizuku 授权";
                runtime.changed();
                return;
            }
            main.postDelayed(this, 500);
        }
    };
    private final Shizuku.OnBinderReceivedListener received;
    private final Shizuku.OnBinderDeadListener dead;
    private ServiceConnection connection;
    private IBackgroundAssistControl control;
    private volatile int generation;
    private boolean busy;
    private boolean closed;
    private int attempts;
    private long nextTry;
    private String error;

    BackgroundAssistRecovery(Context context, BackgroundRuntime runtime) {
        this.runtime = runtime;
        args = new Shizuku.UserServiceArgs(new ComponentName(context, BackgroundAssistUserService.class))
                .tag("background-assist-" + android.os.Process.myUid())
                .version(1).daemon(false).processNameSuffix("background_assist");
        received = () -> {
            if (!closed && runtime.allowed() && !runtime.bound()) request(false);
        };
        dead = () -> {
            if (!busy) return;
            cancel();
            error = "Shizuku 已断开，后台辅助尚未恢复";
            runtime.changed();
        };
        Shizuku.addBinderReceivedListener(received, main);
        Shizuku.addBinderDeadListener(dead, main);
    }

    boolean available() {
        try {
            return !closed && Shizuku.pingBinder() && Shizuku.getVersion() >= 13
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    boolean busy() { return busy; }
    String status() { return busy ? "正在恢复后台辅助" : error == null ? "后台辅助未连接" : error; }

    boolean request(boolean userAction) {
        if (closed || !runtime.allowed() || runtime.bound() || !available()) return false;
        if (busy) return true;
        long now = SystemClock.elapsedRealtime();
        if (userAction) attempts = 0;
        else if (attempts >= 3 || now < nextTry) return false;
        main.removeCallbacks(retry);
        busy = true;
        error = null;
        attempts++;
        nextTry = now + 15000;
        int request = ++generation;
        connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                if (connection != this || request != generation || !runtime.allowed() || !available()) return;
                IBackgroundAssistControl candidate = IBackgroundAssistControl.Stub.asInterface(binder);
                control = candidate;
                worker.execute(() -> {
                    if (request != generation || !runtime.allowed() || !available()) return;
                    String problem;
                    try {
                        problem = candidate.restoreAssist();
                    } catch (RemoteException | RuntimeException failure) {
                        Log.w("FeiQ", "辅助恢复服务失联", failure);
                        problem = "后台辅助恢复服务失联，请重试";
                    }
                    String result = problem;
                    main.post(() -> finished(request, result));
                });
            }

            @Override public void onServiceDisconnected(ComponentName name) {
                if (connection == this && request == generation) failed("后台辅助恢复服务已断开");
            }
            @Override public void onBindingDied(ComponentName name) { onServiceDisconnected(name); }
            @Override public void onNullBinding(ComponentName name) { onServiceDisconnected(name); }
        };
        main.postDelayed(() -> {
            if (request == generation && busy) failed("后台辅助恢复超时，点击重试");
        }, 15000);
        main.postDelayed(checkPermission, 500);
        try {
            Shizuku.bindUserService(args, connection);
        } catch (RuntimeException failure) {
            Log.w("FeiQ", "无法启动辅助恢复服务", failure);
            failed("无法启动辅助恢复，请检查 Shizuku 授权");
        }
        runtime.changed();
        return true;
    }

    private void finished(int request, String problem) {
        if (request != generation || closed) return;
        releaseBinding();
        if (!runtime.allowed()) {
            cancel();
            return;
        }
        if (problem != null) {
            failed(problem);
            return;
        }
        if (runtime.bound()) {
            assistConnected();
            return;
        }
        main.postDelayed(() -> {
            if (request != generation || !busy) return;
            if (runtime.bound()) assistConnected();
            else failed("系统尚未连接后台辅助，点击重试");
        }, 3000);
    }

    void assistConnected() {
        // 重绑可能先收到旧绑定；在途控制必须完成最终写回，不能在中间移除阶段取消。
        if (connection != null) return;
        generation++;
        busy = false;
        error = null;
        attempts = 0;
        nextTry = 0;
        main.removeCallbacksAndMessages(null);
    }

    private void failed(String reason) {
        generation++;
        busy = false;
        error = reason;
        main.removeCallbacksAndMessages(null);
        releaseBinding();
        if (attempts < 3 && runtime.allowed() && !runtime.bound() && available()) {
            main.postDelayed(retry, Math.max(0, nextTry - SystemClock.elapsedRealtime()));
        }
        runtime.changed();
    }

    void cancel() {
        generation++;
        busy = false;
        error = null;
        attempts = 0;
        nextTry = 0;
        main.removeCallbacksAndMessages(null);
        releaseBinding();
    }

    private void releaseBinding() {
        IBackgroundAssistControl previousControl = control;
        control = null;
        if (previousControl != null) {
            try { previousControl.cancel(); }
            catch (RemoteException | RuntimeException unavailable) {
                Log.w("FeiQ", "辅助恢复控制已失联", unavailable);
            }
        }
        ServiceConnection previous = connection;
        connection = null;
        if (previous != null) {
            try {
                if (Shizuku.pingBinder()) Shizuku.unbindUserService(args, previous, true);
            } catch (RuntimeException unavailable) {
                Log.w("FeiQ", "辅助恢复服务释放失败", unavailable);
            }
        }
    }

    @Override public void close() {
        closed = true;
        cancel();
        Shizuku.removeBinderReceivedListener(received);
        Shizuku.removeBinderDeadListener(dead);
        worker.shutdownNow();
    }
}
