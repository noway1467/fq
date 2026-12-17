package org.feiqlight.android;

import android.net.Uri;
import java.io.IOException;
import java.net.BindException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import org.feiqlight.android.core.LanNode;

/** 服务拥有所有开放链接。网络回调先同步切断访问，原网络就绪后串行恢复保存的清单。 */
final class GuestSessions {
    private final ChatService service;
    private final Map<GuestTransfer, GuestLink> opened = new LinkedHashMap<>();
    private volatile LanNode.Transfer restoring;
    String notice;

    boolean isRestoring() { return restoring != null; }

    GuestSessions(ChatService service) { this.service = service; }

    synchronized List<GuestTransfer> active() {
        List<GuestTransfer> result = new ArrayList<>();
        for (GuestTransfer server : opened.keySet()) if (server.active()) result.add(server);
        Collections.reverse(result);
        return result;
    }

    synchronized boolean contains(GuestTransfer server) {
        return server.active() && (opened.containsKey(server) || service.guestTransfer == server);
    }

    boolean publish(GuestTransfer server, GuestLink link, List<Uri> selection, DocumentGrants.Lease grants) {
        try {
            link.publish(service, selection);
        } catch (IOException failure) {
            service.showError(failure.getMessage());
            return false;
        }
        attach(server, link, grants);
        service.guestTransfer = server;
        return true;
    }

    private synchronized void attach(GuestTransfer server, GuestLink link, DocumentGrants.Lease grants) {
        opened.put(server, link);
        if (service.guestTransfer == null) service.guestTransfer = server;
        server.received = () -> service.main.post(service::changed);
        server.warning = service::showError;
        server.onClosed(() -> {
            if (grants != null) grants.close();
            service.main.post(() -> {
                // 暂停时已经摘下旧实例，迟到的清理回调不能撤销恢复后的同一链接。
                if (opened.get(server) == link) end(server);
            });
        });
    }

    synchronized boolean end(GuestTransfer server) {
        GuestLink link = opened.get(server);
        if (link != null) {
            try { link.revoke(service); }
            catch (IOException failure) {
                service.showError(failure.getMessage());
                return false;
            }
            opened.remove(server);
        }
        if (service.guestTransfer == server) {
            List<GuestTransfer> remaining = active();
            service.guestTransfer = remaining.isEmpty() ? null : remaining.get(0);
        }
        close(server);
        return true;
    }

    void close(GuestTransfer server) {
        server.requestStop();
        try {
            service.guestCleanup.execute(() -> {
                server.close();
                if (!server.cleanupError.isEmpty()) service.showError(server.cleanupError);
            });
        } catch (RejectedExecutionException shutdown) {
            server.closeAsync();
        }
    }

    synchronized void requestStop() {
        if (restoring != null) restoring.close();
        for (GuestTransfer server : opened.keySet()) server.requestStop();
        if (service.guestTransfer != null && !opened.containsKey(service.guestTransfer))
            service.guestTransfer.requestStop();
    }

    synchronized void suspend() {
        requestStop();
        restoring = null;
        Set<GuestTransfer> previous = new HashSet<>(opened.keySet());
        if (service.guestTransfer != null) previous.add(service.guestTransfer);
        service.guestTransfer = null;
        opened.clear();
        for (GuestTransfer server : previous) close(server);
    }

    void restore() {
        if (!service.online() || service.stopped || restoring != null) return;
        Set<String> ids = new HashSet<>(GuestLink.index(service).getAll().keySet());
        for (GuestLink link : opened.values()) ids.remove(link.id);
        if (ids.isEmpty()) {
            notice = null;
            return;
        }
        LanNode node = service.node;
        int epoch = node.transportEpoch();
        LanNetwork route = service.lanNetwork();
        LanNode.Transfer task = new LanNode.Transfer();
        restoring = task;
        notice = "正在恢复分享…";
        // 等待上一批监听器释放端口，文件核验继续走可取消的后台队列。
        service.guestCleanup.execute(() -> service.main.post(() -> {
            if (restoring != task || service.stopped) return;
            service.guestTasks.execute(() -> {
                String message = null;
                for (String id : ids) {
                    if (task.isCancelled()) break;
                    try {
                        GuestLink link = GuestLink.read(service, id);
                        if (link.until != 0 && link.until <= System.currentTimeMillis()) {
                            link.revoke(service);
                            continue;
                        }
                        String key = route == null ? "loopback" : route.guestNetworkKey();
                        if (!link.network.equals(key)) {
                            message = "有分享已暂停，等待原局域网和地址恢复";
                            continue;
                        }
                        GuestTransfer server = link.reopen(service, route, task);
                        service.main.post(() -> {
                            if (restoring != task || task.isCancelled() || service.node != node || !service.online()
                                    || node.transportEpoch() != epoch || !GuestLink.index(service).contains(id)) {
                                close(server);
                                return;
                            }
                            attach(server, link, null);
                            server.activateRestored();
                        });
                    } catch (BindException busy) {
                        message = "分享端口被占用，请释放原端口后重试";
                    } catch (Exception error) {
                        message = "有分享未恢复，请检查原文件和读取权限";
                    }
                }
                String result = message;
                service.main.post(() -> {
                    if (restoring != task) return;
                    restoring = null;
                    task.close();
                    notice = result;
                    service.changed();
                    if (result != null) service.showError(result);
                });
            });
        }));
    }
}
