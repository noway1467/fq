package org.feiqlight.android;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import java.io.IOException;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/** 用户启停、系统辅助重连和前台连接只通过这里协调恢复意愿。 */
final class BackgroundRuntime {
    static final String ENABLED = "background_assist_enabled";
    static final String BOOT = "background_assist_boot";
    static final String START = "background-assist-start";
    static final String PAGE = "background-settings";
    private static BackgroundRuntime instance;
    private final Context context;
    private final SharedPreferences prefs;
    private ChatService chat;
    private BackgroundAssistService assist;
    private long generation;
    private long nextRestore;
    private boolean startPending;
    private boolean userStopped;
    private String failure;
    Consumer<Intent> starter;
    IntSupplier bootCount;

    static BackgroundRuntime get(Context context) {
        Context application = context.getApplicationContext();
        if (instance == null || instance.context != application) instance = new BackgroundRuntime(application);
        return instance;
    }

    BackgroundRuntime(Context context) {
        this.context = context;
        prefs = context.getSharedPreferences("settings", 0);
        starter = intent -> context.startForegroundService(intent);
        bootCount = () -> {
            try {
                return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
            } catch (SecurityException unavailable) {
                return -1;
            }
        };
    }

    boolean enabled() { return prefs.getBoolean(ENABLED, false); }
    boolean bound() { return assist != null; }
    boolean windowActive() { return assist != null && assist.overlayActive(); }
    boolean sameBoot() {
        int current = bootCount.getAsInt();
        return current >= 0 && prefs.getInt(BOOT, -1) == current;
    }
    boolean allowed() {
        return !userStopped && enabled() && sameBoot() && prefs.getBoolean("connection_enabled", false);
    }
    boolean active() { return allowed() && windowActive() && chat != null && chat.online() && !chat.disconnecting; }
    boolean busy() { return startPending || chat != null && (chat.connecting || chat.disconnecting); }
    boolean canRetry() {
        return enabled() && bound() && !busy() && (!sameBoot() || chat == null || chat.node == null);
    }

    String status() {
        if (!enabled()) return chat != null && chat.online() ? "普通连接中" : "已关闭";
        if (!sameBoot()) return "点击恢复后台连接";
        if (assist == null) return "后台辅助未连接";
        if (failure != null) return failure;
        if (!windowActive()) return assist.overlayStatus();
        if (chat != null && chat.disconnecting) return "正在断开";
        if (startPending || chat != null && chat.connecting) return "正在连接";
        if (chat == null || chat.node == null) return "点击恢复连接";
        if (!chat.online()) return "等待 Wi-Fi、热点或以太网";
        return "后台连接中";
    }

    String clipboardStatus() {
        if (chat == null) return "连接后可同步剪贴板";
        if (!chat.clipboardSync.anyEnabled()) return "尚未开启联系人同步";
        return chat.shizukuClipboard.status();
    }

    void setEnabled(boolean value) throws IOException {
        if (!value) {
            stopIntent();
            if (chat != null) chat.connections.disconnect();
            return;
        }
        if (assist == null) throw new IOException("请先开启飞Q后台辅助");
        int boot = bootCount.getAsInt();
        if (boot < 0) throw new IOException("无法确认系统启动状态，请稍后重试");
        save(true, true, boot);
        userStopped = false;
        generation++;
        failure = null;
        nextRestore = 0;
        assist.updateOverlay();
        if (chat != null && chat.node != null) chat.backgroundSettingsChanged();
        requestStart(true);
    }

    void stopIntent() throws IOException {
        save(false, false, null);
        userStopped = true;
        generation++;
        startPending = false;
        nextRestore = Long.MAX_VALUE;
        failure = null;
        if (assist != null) assist.updateOverlay();
        changed();
    }

    private void save(boolean enabled, boolean connection, Integer boot) throws IOException {
        Map<String, ?> previous = prefs.getAll();
        SharedPreferences.Editor edit = prefs.edit().putBoolean(ENABLED, enabled)
                .putBoolean("connection_enabled", connection);
        if (boot != null) edit.putInt(BOOT, boot);
        if (edit.commit()) return;
        SharedPreferences.Editor rollback = prefs.edit();
        String[] keys = boot == null ? new String[]{ENABLED, "connection_enabled"}
                : new String[]{ENABLED, "connection_enabled", BOOT};
        for (String key : keys) {
            Object value = previous.get(key);
            if (value == null) rollback.remove(key);
            else if (value instanceof Boolean) rollback.putBoolean(key, (Boolean) value);
            else rollback.putInt(key, (Integer) value);
        }
        if (!rollback.commit()) Log.e("FeiQ", "后台连接设置写盘失败，已恢复运行时旧值");
        throw new IOException("后台连接设置未保存，请检查存储空间");
    }

    void assistConnected(BackgroundAssistService service) {
        assist = service;
        service.updateOverlay();
        recover();
        changed();
    }

    void assistDisconnected(BackgroundAssistService service) {
        if (assist != service) return;
        assist = null;
        changed();
    }

    void serviceCreated(ChatService service) {
        chat = service;
        changed();
    }

    void serviceDestroyed(ChatService service) {
        if (chat != service) return;
        chat = null;
        startPending = false;
        // 系统重建、辅助重新绑定或面板打开才恢复，销毁回调不自行循环拉起。
        changed();
    }

    void connectionChanged() {
        if (chat != null && (chat.node != null || !chat.connecting)) startPending = false;
        changed();
    }

    void explicitConnectionStarted() { userStopped = false; }

    void recover() {
        if (!allowed() || assist == null) return;
        requestStart(false);
    }

    private void requestStart(boolean userAction) {
        if (!allowed() || assist == null) return;
        if (chat != null && (chat.node != null || chat.connecting || chat.disconnecting)) {
            changed();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (startPending && now >= nextRestore) startPending = false;
        if (!userAction && (startPending || now < nextRestore)) return;
        nextRestore = now + 15000;
        startPending = true;
        try {
            starter.accept(new Intent(context, ChatService.class).setAction(START)
                    .putExtra("background_generation", generation));
            failure = null;
        } catch (RuntimeException blocked) {
            startPending = false;
            failure = "系统限制后台启动，点击恢复";
            Log.w("FeiQ", "后台前台服务启动受限", blocked);
        }
        changed();
    }

    boolean accepts(Intent intent) {
        return allowed() && assist != null && intent.getLongExtra("background_generation", -1) == generation;
    }

    void openedByUser() {
        if (enabled() && prefs.getBoolean("connection_enabled", false) && !sameBoot()) {
            try {
                int boot = bootCount.getAsInt();
                if (boot >= 0) save(true, true, boot);
            } catch (IOException error) {
                failure = error.getMessage();
            }
        }
        if (assist != null) assist.updateOverlay();
        recover();
    }

    void changed() { FeiQTileService.refreshListening(); }
}
