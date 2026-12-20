package org.feiqlight.android;

import android.annotation.SuppressLint;
import android.app.*;
import android.content.*;
import android.net.*;
import android.net.wifi.WifiManager;
import android.os.*;
import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Collectors;
import org.feiqlight.android.core.*;

/** 负责局域网节点的建连、切网监听、断开、后台锁与状态通知。 */
final class ServiceConnectionHost {
    private final ChatService service;
    final TransferFailureFeedback.Tracker failureTracker = new TransferFailureFeedback.Tracker();

    ServiceConnectionHost(ChatService service) {
        this.service = service;
    }

    int startCommand(Intent intent, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) {
            service.disconnect();
            return Service.START_NOT_STICKY;
        }
        SharedPreferences prefs = service.getSharedPreferences("settings", Context.MODE_PRIVATE);
        BackgroundRuntime background = BackgroundRuntime.get(service);
        if (intent != null && BackgroundRuntime.START.equals(intent.getAction()) && !background.accepts(intent)) {
            if (service.node == null && !service.connecting) service.stopSelf(startId);
            return Service.START_NOT_STICKY;
        }
        if (intent == null && background.enabled() && !background.allowed()) {
            service.stopSelf(startId);
            return Service.START_NOT_STICKY;
        }
        if (service.stopped || (intent != null && "restore".equals(intent.getAction())
                && !ChatService.shouldRestoreConnection(service))) {
            if (service.node == null && !service.connecting) service.stopSelf(startId);
            return Service.START_NOT_STICKY;
        }
        boolean keepBackground = prefs.getBoolean("keep_background", true)
                || service.clipboardSync.anyEnabled() || background.allowed();
        int mode = keepBackground ? Service.START_STICKY : Service.START_NOT_STICKY;
        if (service.node != null || service.connecting) return mode;
        if (intent == null && (!keepBackground || !prefs.getBoolean("connection_enabled", false))) {
            service.stopSelf(startId);
            return Service.START_NOT_STICKY;
        }
        // 系统回收后可恢复用户仍开启的连接，手动断开后不能被粘性服务重新拉起。
        try {
            background.explicitConnectionStarted();
            service.startForeground(1, notification("connection", "局域网连接", "正在连接…", true));
            connect();
        } catch (IOException | RuntimeException error) {
            service.fail(error);
            service.stopForeground(Service.STOP_FOREGROUND_REMOVE);
            service.stopSelf();
            return Service.START_NOT_STICKY;
        }
        return mode;
    }

    void receiveSettingsChanged() {
        LanNode current = service.node;
        if (current != null) {
            applyLimits(current, service.getSharedPreferences("settings", Context.MODE_PRIVATE));
        }
        service.autoRetry.onSettingsChanged(service.storage.autoRetry());
        if (!service.storage.autoRetry()) {
            for (SendPreparationQueue.Preparation item : service.preparations.preparing) {
                if (item.waiting) service.preparations.stop(item, "自动重试已关闭，草稿已保留");
            }
        }
        service.preparations.recovery.close();
        service.preparations.startNext();
        service.drainReceives();
        service.changed();
    }
    void profileSettingsChanged() {
        LanNode current = service.node;
        if (current != null) {
            applyProfile(current, service.getSharedPreferences("settings", Context.MODE_PRIVATE));
            service.refresh();
        }
    }

    void destroy() {
        BackgroundRuntime.get(service).serviceDestroyed(service);
        service.autoRetry.close();
        service.receives.networkReset();
        service.clipboardSync.close();
        service.clipboardInbox.clear();
        service.shizukuClipboard.close();
        service.screenshotSync.close();
        service.guestHost.suspendGuests();
        service.cancelQueuedTransfers();
        service.preparations.captureWorker.shutdown();
        service.guestHost.closeGateways();
        service.securityConfirmation = null;
        service.guestHost.closeSharing();
        service.diagnostics.record(Diagnostics.Event.Stopped);
        synchronized (service.connectionLock) {
            service.stopped = true;
            service.connectionEpoch++;
            service.connecting = false;
            service.disconnecting = true;
            service.networkReady = false;
            LanNode old = service.node;
            service.node = null;
            // 文档 I/O 可能仍在等待，监听端口不能跟着排队，否则新服务会撞上旧服务的 2425。
            if (old != null) old.stopListening();
            LanNode starting = service.startingNode;
            service.startingNode = null;
            if (starting != null) starting.stopListening();
            // 先使全部旧任务失效，再在队列末尾关闭节点/数据库；不能先读取 null 再让排队任务打开端口。
            service.io.execute(() -> {
                try {
                    if (old != null) old.close();
                }
                finally {
                    try {
                        service.store.recoverPending();
                    }
                    finally {
                        service.store.close();
                        service.historyMirror.close();
                    }
                }
            });
            service.io.shutdown();
        }
        service.receives.stopRejections();
        service.waiting.clear();
        service.cancelTransfer();
        service.connections.releaseNetwork();
        service.main.removeCallbacks(service.notifyChanges);
        service.main.removeCallbacks(service.notifyTransfers);
        service.observers.clear();
        service.retries.shutdownNow();
        service.textRetries.shutdownNow();
        service.transferWorker.shutdownNow();
        service.receiveWorker.shutdownNow();
        service.discovery.shutdownNow();
        service.archive.shutdownNow();
        service.toolTasks.shutdownNow();
        service.guestTasks.shutdownNow();
        service.guestCleanup.shutdown();
        // shutdownNow 会丢弃尚未执行的复制任务，它们不会进入 finally；销毁时也需归还 IME 授权。
        Runnable cleanup = service.transferCleanup;
        if (cleanup != null) cleanup.run();
    }

    Notification notification(String channel, String title, String text, boolean ongoing) {
        PendingIntent open = PendingIntent.getActivity(
                service, 0, new Intent(service, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = new Notification.Builder(service, channel)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(ongoing)
                .setAutoCancel(!ongoing)
                .setVisibility(Notification.VISIBILITY_PRIVATE);
        if (ongoing) {
            PendingIntent stop = PendingIntent.getService(
                    service, 1, new Intent(service, ChatService.class).setAction("stop"),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            builder.addAction(new Notification.Action.Builder(null, "断开", stop).build());
        }
        return builder.build();
    }

    void connect() throws IOException {
        synchronized (service.connectionLock) {
            if (service.stopped || service.node != null || service.connecting) return;
            BackgroundRuntime.get(service).explicitConnectionStarted();
            service.diagnostics.record(Diagnostics.Event.Connecting);
            service.networkReady = false;
            long epoch = ++service.connectionEpoch;
            service.disconnecting = false;
            service.connecting = true;
            service.status = "正在连接…";
            service.io.execute(() -> connectInBackground(epoch));
        }
        service.changed();
        BackgroundRuntime.get(service).connectionChanged();
    }

    private void connectInBackground(long epoch) {
        if (!service.currentConnection(epoch)) return;
        LanNode next = null;
        try {
            SharedPreferences prefs = service.getSharedPreferences("settings", ChatService.MODE_PRIVATE);
            String login = prefs.getString("login", null);
            if (login == null) {
                login = "android-" + UUID.randomUUID().toString().substring(0, 8);
                prefs.edit().putString("login", login).apply();
            }
            String deviceId = Protocol.normalizeDeviceId(prefs.getString("device_id", null));
            if (deviceId == null) {
                deviceId = UUID.randomUUID().toString().replace("-", "");
                if (!prefs.edit().putString("device_id", deviceId).commit()) {
                    throw new IOException("无法保存本机身份");
                }
            }
            next = service.connectionFactory.apply(prefs, new LanNode.Listener() {
                @Override public void peersChanged() {
                    if (service.currentConnection(epoch)) service.requestPublish();
                }
                @Override public void error(String text) {
                    if (service.currentConnection(epoch)) service.showError(text);
                }
                @Override public void networkStateChanged(boolean available, String reason) {
                    service.main.post(() -> {
                        if (service.currentConnection(epoch)) updateNetworkStatus(available, reason);
                    });
                }
                @Override public void networkReset() {
                    if (service.currentConnection(epoch)) {
                        failureTracker.clear();
                        service.autoRetry.onNetworkReset();
                        service.guestHost.requestStopGuest();
                        service.guestHost.closeGateways();
                        PhoneRemoteService.stopActive();
                    }
                    service.main.post(() -> {
                        if (service.currentConnection(epoch)) {
                            service.replayProgress.clear();
                            service.shizukuClipboard.suspend();
                            service.screenshotSync.suspend();
                            service.receives.networkReset();
                            service.preparations.networkReset();
                            service.guestHost.suspendGuests();
                            if (service.online()) service.guestHost.sessions.restore();
                            service.guestHost.closeSharing();
                        }
                    });
                }
                @Override public boolean commitOutgoing(LanNode.Peer peer, LanNode.Message message) throws IOException {
                    return service.transfers.commitOutgoing(peer, message, epoch);
                }
                @Override public void message(LanNode.Peer peer, LanNode.Message message, boolean update) {
                    if (!message.outgoing || update || service.currentConnection(epoch)) {
                        service.transfers.incoming(peer, message, update, epoch);
                    }
                }
                @Override public void fileProgress(
                        LanNode.Peer peer, long packet, long file, int percent, String state, double speed) {
                    service.transfers.outgoingProgress(peer, packet, file, percent, state, speed, epoch);
                }
                @Override public void offerCanceled(LanNode.Peer peer, long packet) {
                    service.receives.offerCanceled(peer, packet, null, epoch);
                }
                @Override public void offerFileCanceled(LanNode.Peer peer, long packet, int fileId) {
                    service.receives.offerCanceled(peer, packet, fileId, epoch);
                }
            });
            next.setDeviceId(deviceId);
            applyProfile(next, prefs);
            next.allowClipboardPush = prefs.getBoolean("allow_lan_clipboard_push", false);
            next.clipboardReceiver = service.clipboardInbox;
            next.clipboardSyncAllowed = service.clipboardSync::enabled;
            next.setSourceResolver(key -> new DocumentSource(service, Uri.parse(key)));
            next.configureSecurity(
                    new File(service.getFilesDir(), "security"),
                    AppIdentity.get(service),
                    (name, code) -> service.securityConfirmation != null
                            && service.securityConfirmation.confirm(name, code));
            service.storageMaintenance.cleanStaging(next);
            Map<String, String> savedStates = new HashMap<>();
            for (ChatStore.TransferState state : service.store.transfers()) {
                savedStates.put(state.key, state.state);
            }
            next.restoreOutgoingStates(savedStates);
            next.replayCompletedOutgoingStates();
            next.rememberPeers(
                    service.store.conversations().stream().map(c -> c.peer).collect(Collectors.toList()));
            next.rememberEndpoints(
                    service.store.conversations().stream()
                            .map(c -> c.peer.endpoint)
                            .collect(Collectors.toList()));
            final LanNetwork route = service.networkFactory.apply(
                    service.getSystemService(ConnectivityManager.class));
            next.setSocketBinding(route);
            // 先登记再复核请求，断开/销毁才能释放 start() 尚未返回的监听。
            service.startingNode = next;
            if (!service.currentConnection(epoch)) {
                next.close();
                return;
            }
            next.start();
            // 节点只在成功启动且仍属于本次请求时发布；销毁/断开不能漏掉尚未发布的节点。
            synchronized (service.connectionLock) {
                if (service.currentConnection(epoch)) {
                    service.node = next;
                    service.lanNetwork = route;
                }
                if (service.startingNode == next) service.startingNode = null;
            }
            if (service.node != next) {
                next.close();
                return;
            }
            final LanNode connected = next;
            service.main.post(() -> finishConnectOnMain(epoch, connected, route, prefs));
            try {
                service.publish();
            } catch (Exception error) {
                service.fail(error);
            }
        } catch (Exception error) {
            if (next != null) next.close();
            synchronized (service.connectionLock) {
                if (service.node == next) service.node = null;
            }
            service.main.post(() -> {
                if (!service.currentConnection(epoch)) return;
                service.connecting = false;
                service.status = "连接失败";
                BackgroundRuntime.get(service).connectionChanged();
                service.stopForeground(ChatService.STOP_FOREGROUND_REMOVE);
                service.stopSelf();
                service.changed();
                service.fail(error);
            });
        } finally {
            synchronized (service.connectionLock) {
                if (service.startingNode == next) service.startingNode = null;
            }
        }
    }

    private void finishConnectOnMain(long epoch, LanNode connected, LanNetwork route, SharedPreferences prefs) {
        if (!service.currentConnection(epoch) || service.node != connected) return;
        try {
            WifiManager wifi = (WifiManager) service.getApplicationContext()
                    .getSystemService(ChatService.WIFI_SERVICE);
            if (wifi != null) {
                service.multicast = wifi.createMulticastLock("FeiqLight");
                service.multicast.setReferenceCounted(false);
                service.multicast.acquire();
            }
            backgroundSettingsChanged();
            service.connectivity = service.getSystemService(ConnectivityManager.class);
            service.callback = new ConnectivityManager.NetworkCallback() {
                private void update(Network network, boolean lost) {
                    synchronized (service.connectionLock) {
                        if (!service.currentConnection(epoch) || service.node != connected) return;
                        if (lost) route.lost(network);
                        else route.track(network);
                        connected.networkChanged();
                    }
                }
                @Override public void onAvailable(Network network) {
                    service.diagnostics.record(Diagnostics.Event.NetworkChanged);
                    update(network, false);
                }
                @Override public void onLost(Network network) { update(network, true); }
                @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
                    update(network, false);
                }
                @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
                    update(network, false);
                }
                @Override public void onBlockedStatusChanged(Network network, boolean blocked) {
                    update(network, false);
                }
            };
            NetworkRequest request = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            service.connectivity.registerNetworkCallback(request, service.callback);
            IntentFilter tetherFilter = new IntentFilter();
            tetherFilter.addAction("android.net.wifi.WIFI_AP_STATE_CHANGED");
            tetherFilter.addAction("android.net.conn.TETHER_STATE_CHANGED");
            service.tetherReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (service.currentConnection(epoch) && service.node == connected) {
                        connected.networkChanged();
                    }
                }
            };
            if (Build.VERSION.SDK_INT >= 33) {
                service.registerReceiver(service.tetherReceiver, tetherFilter, Context.RECEIVER_EXPORTED);
            } else {
                service.registerReceiver(service.tetherReceiver, tetherFilter);
            }
        } catch (RuntimeException error) {
            service.showError("自动发现受限，可手动添加 IP");
        }
        // 建连期间设置仍可保存；发布节点时补上最新资料，端口则以实际监听值为准。
        applyProfile(connected, prefs);
        service.connecting = false;
        service.connectedPort = connected.port();
        BackgroundRuntime.get(service).connectionChanged();
        updateNetworkStatus(connected.networkAvailable(), connected.networkStatus());
        connected.networkChanged();
        // 已在线的旧客户端不一定再产生上线边沿；节点发布后恢复保存的自动重试意愿。
        service.scheduleAutoRetry();
    }

    static int downloadLimit(SharedPreferences prefs) {
        return TransferRate.normalizedLimit(prefs.getInt("download_limit_kib", 0));
    }
    private static void applyLimits(LanNode target, SharedPreferences prefs) {
        target.setConcurrentReceiveLimit(ChatService.concurrentReceiveLimit(prefs));
        target.setDownloadLimitKiB(downloadLimit(prefs));
        target.setPendingFileLimit(SendFiles.limit(prefs, "pending_file_limit", 10000));
    }
    static void applyProfile(LanNode target, SharedPreferences prefs) {
        applyLimits(target, prefs);
        String avatar = Protocol.normalizeAvatar(prefs.getString("avatar", "default"));
        target.setAvatar(avatar == null ? "default" : avatar);
        target.nickname = prefs.getString("name", Build.MODEL);
        target.group = prefs.getString("group", "我的局域网");
    }

    void updateNetworkStatus(boolean available, String reason) {
        if (service.node == null || service.connecting || service.stopped) return;
        boolean normal = available && reason.isEmpty();
        String next = normal ? "已连接 · 端口 " + service.connectedPort : reason;
        if (next.equals(service.status)) return;
        if (available && !service.networkReady) service.diagnostics.record(Diagnostics.Event.Connected);
        else if (!available) service.diagnostics.record(Diagnostics.Event.NetworkWaiting);
        boolean recovered = available && !service.networkReady;
        service.networkReady = available;
        service.status = next;
        BackgroundRuntime.get(service).connectionChanged();
        service.screenshotSync.stateChanged();
        service.changed();
        String notice = normal ? "已连接局域网" : service.status;
        service.getSystemService(NotificationManager.class)
                .notify(1, notification("connection", "飞Q正在运行", notice, true));
        if (available && service.online()) {
            if (service.guestHost.sharedFiles() == null) service.restoreSharing();
            service.drainReceives();
        }
        if (recovered) {
            service.guestHost.sessions.restore();
            service.autoRetry.onNetworkRecovered();
            service.requestPublish();
        }
    }

    String contactStatus() {
        LanNode current = service.node;
        if (current == null || !service.online()) return service.status;
        long onlineCount = service.conversations.stream()
                .filter(item -> !item.hidden && item.peer.online)
                .count();
        String warning = current.networkStatus();
        return onlineCount == 0 && !warning.isEmpty() ? warning : onlineCount + " 人在线";
    }

    String connectionDetails() {
        LanNode current = service.node;
        String failureLine = "\n最近失败：" + failureTracker.summary();
        if (current == null) {
            int rawPort = service.getSharedPreferences("settings", ChatService.MODE_PRIVATE).getInt("port", 2425);
            int configured = rawPort >= 1024 && rawPort <= 65535 ? rawPort : 2425;
            return "当前网络：" + service.status + "\n监听端口：UDP / TCP " + configured + "（未监听）" + failureLine;
        }
        String reason = current.networkStatus();
        if (!current.networkAvailable()) {
            return "当前网络：" + reason + "\n监听端口：UDP / TCP " + current.port() + failureLine;
        }
        return "当前网络：" + current.networkDescription()
                + "\n监听端口：UDP / TCP " + current.port() + " 已监听"
                + (reason.isEmpty() ? "" : " · " + reason)
                + failureLine
                + "\n找不到设备？请检查端口、防火墙和热点隔离，或手动添加 IP。";
    }

    void disconnect() {
        failureTracker.clear();
        service.autoRetry.onNetworkReset();
        service.transfers.dismissOutcome();
        service.screenshotSync.suspend();
        service.shizukuClipboard.suspend();
        service.receives.networkReset();
        service.clipboardInbox.clear();
        service.replayProgress.clear();
        service.guestHost.suspendGuests();
        service.cancelQueuedTransfers();
        service.guestHost.closeGateways();
        PhoneRemoteService.stopActive();
        service.guestHost.closeSharing();
        service.diagnostics.record(Diagnostics.Event.Disconnected);
        synchronized (service.connectionLock) {
            if (service.stopped) return;
            long epoch = ++service.connectionEpoch;
            LanNode old = service.node;
            service.node = null;
            service.disconnecting = true;
            service.connecting = false;
            service.networkReady = false;
            service.status = "正在断开…";
            if (old != null) old.stopListening();
            LanNode starting = service.startingNode;
            service.startingNode = null;
            if (starting != null) starting.stopListening();
            // 网络立即停止；记录落盘仍与建连串行，旧完成回调不得停止新连接。
            service.io.execute(() -> {
                if (old != null) old.close();
                try {
                    service.publish();
                } catch (Exception error) {
                    service.fail(error);
                }
                service.main.post(() -> {
                    if (!service.currentConnection(epoch)) return;
                    service.disconnecting = false;
                    service.status = "已断开";
                    BackgroundRuntime.get(service).connectionChanged();
                    service.stopForeground(ChatService.STOP_FOREGROUND_REMOVE);
                    service.stopSelf();
                    service.changed();
                });
            });
        }
        service.waiting.clear();
        service.cancelTransfer();
        releaseNetwork();
        service.changed();
        BackgroundRuntime.get(service).connectionChanged();
        for (Map.Entry<String, ChatService.FileProgress> entry : service.fileProgress.entrySet()) {
            ChatService.FileProgress value = entry.getValue();
            if (TransferStage.active(value.state)) {
                entry.setValue(new ChatService.FileProgress(value.percent, "连接已断开", null));
            }
        }
        service.main.removeCallbacks(service.notifyTransfers);
        service.main.post(service.notifyTransfers);
    }

    void releaseNetwork() {
        releaseBackgroundLocks();
        if (service.multicast != null && service.multicast.isHeld()) service.multicast.release();
        service.multicast = null;
        if (service.callback != null && service.connectivity != null) {
            try {
                service.connectivity.unregisterNetworkCallback(service.callback);
            } catch (RuntimeException ignored) { }
        }
        service.callback = null;
        if (service.tetherReceiver != null) {
            try {
                service.unregisterReceiver(service.tetherReceiver);
            } catch (RuntimeException ignored) { }
        }
        service.tetherReceiver = null;
        LanNetwork route = service.lanNetwork;
        service.lanNetwork = null;
        if (route != null) route.clearTrackedNetworks();
    }

    @SuppressLint("WakelockTimeout")
    void backgroundSettingsChanged() {
        service.shizukuClipboard.stateChanged();
        service.screenshotSync.stateChanged();
        releaseBackgroundLocks();
        SharedPreferences prefs = service.getSharedPreferences("settings", ChatService.MODE_PRIVATE);
        if (service.node == null
                || service.stopped
                || service.disconnecting
                || (!prefs.getBoolean("keep_background", true) && !service.clipboardSync.anyEnabled()
                    && !BackgroundRuntime.get(service).allowed())) {
            return;
        }
        // 锁随用户开启的前台连接生存；断开、销毁和关闭此设置均立即释放。
        try {
            PowerManager power = service.getSystemService(PowerManager.class);
            service.cpuLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FeiqLight:connection");
            service.cpuLock.setReferenceCounted(false);
            service.cpuLock.acquire();
            WifiManager wifi = (WifiManager) service.getApplicationContext()
                    .getSystemService(ChatService.WIFI_SERVICE);
            if (wifi != null) {
                service.wifiLock = wifi.createWifiLock(
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FeiqLight:connection");
                service.wifiLock.setReferenceCounted(false);
                service.wifiLock.acquire();
            }
        } catch (RuntimeException error) {
            releaseBackgroundLocks();
            service.showError("后台连接保护未开启：" + error.getMessage());
        }
    }

    private void releaseBackgroundLocks() {
        if (service.cpuLock != null && service.cpuLock.isHeld()) service.cpuLock.release();
        service.cpuLock = null;
        if (service.wifiLock != null && service.wifiLock.isHeld()) service.wifiLock.release();
        service.wifiLock = null;
    }

    void refresh() {
        if (service.stopped) return;
        service.refreshAgain.set(true);
        if (!service.refreshQueued.compareAndSet(false, true)) return;
        LanNode current = service.node;
        long epoch = service.connectionEpoch;
        // 扫描期间的新请求至少再执行一次，不能把 DHCP 就绪后的最后一次刷新丢掉。
        try {
            service.discovery.execute(() -> {
                try {
                    do {
                        service.refreshAgain.set(false);
                        if (current != null && service.node == current && service.currentConnection(epoch)) {
                            current.refresh();
                        }
                    } while (service.refreshAgain.get() && service.currentConnection(epoch));
                } catch (IOException error) {
                    if (service.currentConnection(epoch)) service.fail(error);
                } finally {
                    service.refreshQueued.set(false);
                    if (service.refreshAgain.get() && !service.stopped) refresh();
                }
            });
        } catch (RejectedExecutionException ignored) {
            service.refreshQueued.set(false);
        }
    }

    void probe(String address) {
        if (service.stopped) return;
        long epoch = service.connectionEpoch;
        try {
            service.discovery.execute(() -> {
                try {
                    if (service.currentConnection(epoch)) {
                        service.requireNode().probe(LanNode.endpoint(address));
                    }
                } catch (IOException error) {
                    if (service.currentConnection(epoch)) service.fail(error);
                }
            });
        } catch (RejectedExecutionException ignored) { }
    }
}
