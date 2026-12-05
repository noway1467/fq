package org.feiqlight.android;

import android.content.Intent;
import android.os.Handler;
import android.os.SystemClock;

/** 自动恢复只在可见页面提交；失败有限重试，主动停止和页面离开立即取消。 */
final class ConnectionRestore {
    private static final long[] DELAYS = {2000, 5000, 15000};
    private final MainActivity activity;
    private final Handler main;
    private final Runnable retry = this::check;
    private ChatService target;
    private int attempts;
    private long retryAt;

    ConnectionRestore(MainActivity activity) {
        this.activity = activity;
        main = activity.mainHandler();
    }

    void resumed() {
        if (attempts >= DELAYS.length) {
            attempts = 0;
            retryAt = 0;
        }
    }

    void pause() { main.removeCallbacks(retry); }

    void serviceDisconnected() {
        pause();
        target = null;
        attempts = 0;
        retryAt = 0;
    }

    void check() {
        pause();
        ChatService service = activity.service;
        if (!activity.resumed || !activity.visible || activity.isFinishing() || activity.isDestroyed()
                || service == null || service.stopped) return;
        if (!ChatService.shouldRestoreConnection(activity)) {
            attempts = 0;
            retryAt = 0;
            return;
        }
        if (target != service) {
            target = service;
            attempts = 0;
            retryAt = 0;
        }
        if (service.node != null && !service.connecting) {
            attempts = 0;
            retryAt = 0;
            return;
        }
        // 节点本身会处理断网、端口等待；不能因还未在线而另建一份连接。
        if (service.connectionActive()) {
            main.postDelayed(retry, 1000);
            return;
        }
        if (attempts >= DELAYS.length) return;
        long now = SystemClock.elapsedRealtime();
        if (now < retryAt) {
            main.postDelayed(retry, retryAt - now);
            return;
        }
        retryAt = now + DELAYS[attempts++];
        try {
            activity.startForegroundService(new Intent(activity, ChatService.class).setAction("restore"));
        } catch (RuntimeException failure) {
            activity.error((attempts < DELAYS.length ? "自动连接启动失败，将有限重试："
                    : "自动连接启动失败，请点击连接重试：") + failure.getMessage());
        }
        main.postDelayed(retry, retryAt - now);
    }
}
