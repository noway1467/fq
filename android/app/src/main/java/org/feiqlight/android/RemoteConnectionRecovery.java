package org.feiqlight.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.SystemClock;
import java.util.function.Consumer;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.ToolsHttp;

/** 远控页面仅恢复用户原设备的入口；主动离开页面后旧回调失效。 */
final class RemoteConnectionRecovery implements ChatService.Observer, AutoCloseable {
    private final RemoteActivity activity;
    private final Handler main;
    private final Consumer<Intent> load;
    private final Consumer<String> status;
    private final String peerId;
    private final boolean phone;
    private ChatService service;
    private LanNode previousNode;
    private int previousEpoch, attempts, generation;
    private long retryAt;
    private boolean active, requested, busy, bound, initialized;
    private boolean wanted = true;
    private final Runnable retry = this::changed;
    private final ServiceConnection binding = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((ChatService.LocalBinder) binder).service();
            service.observe(RemoteConnectionRecovery.this);
        }
        @Override public void onServiceDisconnected(ComponentName name) { service = null; }
    };

    RemoteConnectionRecovery(RemoteActivity activity, Handler main, Consumer<Intent> load, Consumer<String> status) {
        this.activity = activity;
        this.main = main;
        this.load = load;
        this.status = status;
        peerId = activity.getIntent().getStringExtra("peer_id");
        phone = activity.getIntent().getBooleanExtra("phone", false);
        if (peerId != null && !peerId.isEmpty())
            bound = activity.bindService(new Intent(activity, ChatService.class), binding, 0);
    }

    void resume() { active = true; retryAt = 0; changed(); }
    void pause() { active = false; generation++; busy = false; main.removeCallbacks(retry); }
    void stop() {
        wanted = false;
        requested = false;
        generation++;
        busy = false;
        main.removeCallbacks(retry);
    }
    void start() {
        wanted = true;
        attempts = 0;
        retryAt = 0;
        changed();
    }
    void connected() { attempts = 0; }
    boolean request() {
        if (!bound || peerId == null) return false;
        if (!wanted) return true;
        requested = true;
        changed();
        return true;
    }
    @Override public void error(String text) { }
    @Override public void changed() {
        if (!active || !wanted || service == null || activity.isFinishing()) return;
        LanNode node = service.node;
        if (!initialized) {
            initialized = true;
            previousNode = node;
            previousEpoch = node == null ? 0 : node.transportEpoch();
        }
        if (node != previousNode || node != null && node.transportEpoch() != previousEpoch) {
            previousNode = node;
            previousEpoch = node == null ? 0 : node.transportEpoch();
            requested = true;
            attempts = 0;
            retryAt = 0;
            main.removeCallbacks(retry);
            generation++;
            busy = false;
        }
        if (!requested || busy || SystemClock.uptimeMillis() < retryAt) return;
        if (service.stopped || service.disconnecting || node == null) {
            status.accept("连接已断开，请返回飞Q连接后重试");
            return;
        }
        LanNode.Peer peer = node.peers().stream().filter(value -> peerId.equals(value.id()) && value.online)
                .findFirst().orElse(null);
        if (peer == null || !node.networkAvailable()) {
            status.accept("等待原设备重新上线…");
            return;
        }
        if (!node.isPeerTrusted(peer)) {
            status.accept("设备身份已变化，请返回联系人重新核对");
            return;
        }
        if (attempts >= 4) {
            status.accept("连接未恢复，请返回联系人重新打开远控");
            return;
        }
        busy = true;
        int request = generation;
        int delay = Math.min(4000, 500 << attempts++);
        status.accept("正在恢复原设备的远控连接…");
        int port = phone ? PhoneRemoteAccess.portFor(peer.endpoint.getPort()) : ToolsHttp.portFor(peer.endpoint.getPort());
        service.guestHost.openTool(peer, port, "remote", phone, intent -> {
            if (!active || request != generation) return;
            busy = false;
            requested = false;
            retryAt = 0;
            main.removeCallbacks(retry);
            load.accept(intent);
        }, reason -> {
            if (!active || request != generation) return;
            busy = false;
            status.accept(reason);
            retryAt = SystemClock.uptimeMillis() + delay;
            main.removeCallbacks(retry);
            main.postDelayed(retry, delay);
        });
    }
    @Override public void close() {
        pause();
        if (service != null) service.remove(this);
        if (bound) activity.unbindService(binding);
        bound = false;
    }
}
