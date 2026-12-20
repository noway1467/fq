package org.feiqlight.android;

import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.widget.Toast;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.feiqlight.android.core.*;

/** 负责访客局域网分享、本机文件夹共享、设备工具网关与配对码操作。 */
final class GuestToolsHost {
    private final ChatService service;
    final GuestSessions sessions;
    private final List<ToolsGateway> gateways = new CopyOnWriteArrayList<>();
    private SharedFiles sharedFiles;
    private volatile long guestEpoch;
    private volatile LanNode.Transfer guestPreparation;
    private DocumentGrants.Lease preparationGrants;
    private DocumentGrants.Lease selectedGrants;
    private final List<Uri> selectedGuestFiles = new ArrayList<>();
    private long selectionRevision;
    private long sharingEpoch;

    GuestToolsHost(ChatService service) {
        this.service = service;
        sessions = new GuestSessions(service);
    }

    void pushClipboard(LanNode.Peer peer, String text) {
        service.discovery.execute(() -> {
            try {
                String result = LanClipboard.push(service.requireNode(), peer, text);
                service.main.post(() -> Toast.makeText(
                        service, ClipboardInbox.resultText(result), Toast.LENGTH_LONG).show());
            } catch (IOException error) {
                service.showError("推送剪贴板未完成：" + error.getMessage());
            }
        });
    }

    void connectionCode(Consumer<String> ready) {
        service.discovery.execute(() -> {
            try {
                LanNode current = service.requireNode();
                LanNetwork route = service.lanNetwork();
                if (route == null) throw new IOException("没有可分享的物理私网地址");
                String deviceId = service.getSharedPreferences("settings", 0).getString("device_id", null);
                String code = PairingCode.create(
                        deviceId, current.security().fingerprint, route.addresses(), current.port());
                service.main.post(() -> {
                    if (service.node == current) ready.accept(code);
                });
            } catch (IOException error) {
                service.showError(error.getMessage());
            }
        });
    }

    void pairCode(String code) {
        service.discovery.execute(() -> {
            try {
                LanNode current = service.requireNode();
                LanNode.Peer peer = PairingCode.parse(code).connect(current);
                service.main.post(() -> {
                    if (service.node == current) {
                        service.publish();
                        Toast.makeText(service, "已完成与 " + peer.name + " 的配对", Toast.LENGTH_LONG).show();
                    }
                });
            } catch (IOException error) {
                service.showError(error.getMessage());
            }
        });
    }

    void enableClipboardSync(LanNode.Peer peer, Runnable ready, Consumer<String> failed) {
        if (service.stopped) return;
        LanNode current = service.node;
        long epoch = service.connectionEpoch();
        int transport = current == null ? 0 : current.transportEpoch();
        service.toolTasks.execute(() -> {
            try {
                if (!service.currentConnection(epoch)) return;
                if (current == null) throw new IOException("请先连接局域网");
                if (!current.isPeerTrusted(peer)) current.verifyPeer(peer);
                service.main.post(() -> {
                    if (!service.currentConnection(epoch)
                            || service.node != current
                            || transport != current.transportEpoch()) {
                        failed.accept("连接已变化，请重试");
                        return;
                    }
                    try {
                        service.clipboardSync.setEnabled(peer, true);
                        ready.run();
                    } catch (IOException error) {
                        failed.accept(error.getMessage());
                    }
                });
            } catch (Exception error) {
                String message = error.getMessage() == null ? "配对验证未完成" : error.getMessage();
                service.main.post(() -> failed.accept(message));
            }
        });
    }

    void openTool(LanNode.Peer peer, int port, String mode, boolean phone, Consumer<Intent> ready) {
        openTool(peer, port, mode, phone, ready, service::showError);
    }

    void openTool(LanNode.Peer peer, int port, String mode, boolean phone,
                  Consumer<Intent> ready, Consumer<String> failed) {
        if (service.stopped) {
            failed.accept("连接已断开，请先连接局域网");
            return;
        }
        LanNode current = service.node;
        LanNetwork route = service.lanNetwork();
        long epoch = service.connectionEpoch();
        int transport = current == null ? 0 : current.transportEpoch();
        service.toolTasks.execute(() -> {
            try {
                if (current == null || route == null) throw new IOException("请先连接局域网");
                current.verifyPeer(peer);
                ToolsGateway gateway;
                synchronized (gateways) {
                    if (!service.currentConnection(epoch)
                            || service.node != current
                            || transport != current.transportEpoch()
                            || service.disconnecting) {
                        throw new IOException("连接已变化，正在等待网络恢复");
                    }
                    gateways.removeIf(ToolsGateway::isClosed);
                    ToolsGateway existing = gateways.stream()
                            .filter(value -> value.matches(peer, port))
                            .findFirst()
                            .orElse(null);
                    if (existing == null && gateways.size() >= 8) {
                        throw new IOException("已打开 8 个设备工具入口，请等待空闲入口回收后重试");
                    }
                    gateway = existing == null
                            ? new ToolsGateway(current.security(), peer, port, route, current)
                            : existing;
                    if (existing == null) gateways.add(gateway);
                }
                service.main.post(() -> {
                    if (!service.currentConnection(epoch)
                            || service.node != current
                            || transport != current.transportEpoch()) {
                        synchronized (gateways) {
                            gateways.remove(gateway);
                        }
                        gateway.close();
                        failed.accept("连接已变化，正在等待网络恢复");
                        return;
                    }
                    Uri target = Uri.parse(gateway.url() + "#" + mode);
                    ready.accept(ChatService.toolIntent(service, target, peer.id(), mode, phone));
                });
            } catch (Exception error) {
                String reason = error.getMessage() == null ? "远控连接未恢复" : error.getMessage();
                service.main.post(() -> failed.accept(reason));
            }
        });
    }

    List<String> localAddresses() throws IOException {
        LanNetwork route = service.lanNetwork();
        if (route == null) {
            route = service.networkFactory.apply(service.getSystemService(ConnectivityManager.class));
        }
        return route.addresses();
    }

    void forgetSecurity(LanNode.Peer peer) {
        service.queue(() -> {
            try {
                service.autoRetry.stopWaitingTexts(peer.id(), "设备信任已撤销，已停止发送");
                LanNode current = service.node;
                String revoked = current == null ? AppIdentity.get(service).forget(peer.deviceId) : current.forgetSecurity(peer);
                if (revoked != null) {
                    RejectionOutbox.forget(service.store, revoked);
                    new ToolsPairings(service).forgetFingerprint(revoked);
                }
                service.main.post(() -> {
                    service.preparations.cancelPeer(peer.id());
                    synchronized (gateways) {
                        gateways.removeIf(ToolsGateway::isClosed);
                    }
                });
                service.showError("已撤销设备信任，下次连接需重新核对");
            } catch (Exception error) {
                service.fail(error);
            }
        });
    }

    // 只移除本次快照中的实例，避免网络线程清空刚由 UI 加入的新网关。
    void closeGateways() {
        List<ToolsGateway> closing;
        synchronized (gateways) {
            closing = new ArrayList<>(gateways);
            gateways.clear();
        }
        for (ToolsGateway gateway : closing) gateway.close();
    }

    GuestTransfer guestTransfer() {
        return service.guestTransfer;
    }

    List<Uri> guestFiles() { return new ArrayList<>(selectedGuestFiles); }

    void selectGuestFiles(List<Uri> files) throws IOException {
        DocumentGrants.Lease next = DocumentGrants.get(service).borrow(files);
        DocumentGrants.Lease previous = selectedGrants;
        selectedGrants = next;
        selectedGuestFiles.clear();
        selectedGuestFiles.addAll(new LinkedHashSet<>(files));
        selectionRevision++;
        if (previous != null) previous.close();
    }

    void clearGuestFiles() {
        DocumentGrants.Lease previous = selectedGrants;
        selectedGrants = null;
        selectedGuestFiles.clear();
        selectionRevision++;
        if (previous != null) previous.close();
    }

    void requestStopGuest() {
        sessions.requestStop();
    }

    void stopGuest() {
        cancelPreparation();
        GuestTransfer selected = service.guestTransfer;
        if (selected != null) sessions.end(selected);
    }

    void suspendGuests() {
        cancelPreparation();
        sessions.suspend();
    }

    private void cancelPreparation() {
        guestEpoch++;
        LanNode.Transfer task = guestPreparation;
        guestPreparation = null;
        if (task != null) task.close();
        DocumentGrants.Lease preparing = preparationGrants;
        preparationGrants = null;
        if (preparing != null) preparing.close();
        clearGuestFiles();
    }

    void startGuest(List<Uri> files, boolean upload, boolean text, Consumer<Boolean> done) {
        startGuestForResult(files, upload, text, created -> done.accept(created != null));
    }

    void startGuestForResult(List<Uri> files, boolean upload, boolean text, Consumer<GuestTransfer> done) {
        if (!service.online()) {
            service.showError("请先连接局域网");
            done.accept(null);
            return;
        }
        if (guestPreparation != null) {
            service.showError("正在准备临时传输，请稍候");
            done.accept(null);
            return;
        }
        final DocumentGrants.Lease grants;
        try {
            grants = DocumentGrants.get(service).borrow(files);
        } catch (IOException error) {
            service.showError(error.getMessage());
            done.accept(null);
            return;
        }
        long selection = selectionRevision;
        long epoch = guestEpoch;
        LanNetwork route = service.lanNetwork();
        LanNode current = service.node;
        int transport = current.transportEpoch();
        LanNode.Transfer task = new LanNode.Transfer();
        guestPreparation = task;
        preparationGrants = grants;
        try {
            service.guestTasks.execute(() -> {
                boolean transferred = false;
                try {
                    List<LanNode.Source> sources = new ArrayList<>();
                    Map<String, String> relatives = new HashMap<>();
                    Set<String> selected = new HashSet<>();
                    for (Uri uri : files) {
                        ChatService.checkTransfer(task);
                        if (DocumentsContract.isTreeUri(uri) && !DocumentsContract.isDocumentUri(service, uri)) {
                            List<SendFiles.Entry> entries = SendFiles.folder(
                                    service, uri, StoreZipWriter.MAX_ENTRIES - sources.size(), task);
                            for (SendFiles.Entry entry : entries) {
                                if (selected.add(entry.uri.toString())) {
                                    sources.add(new DocumentSource(service, entry.uri, uri, entry.relative, task));
                                    relatives.put(entry.uri.toString(), entry.relative);
                                    if (sources.size() > StoreZipWriter.MAX_ENTRIES) {
                                        throw new IOException("单次最多 " + StoreZipWriter.MAX_ENTRIES + " 个文件");
                                    }
                                }
                            }
                        } else if (selected.add(uri.toString())) {
                            sources.add(new DocumentSource(service, uri, task));
                        }
                        if (sources.size() > StoreZipWriter.MAX_ENTRIES) {
                            throw new IOException("单次最多 " + StoreZipWriter.MAX_ENTRIES + " 个文件");
                        }
                    }
                    ChatService.checkTransfer(task);
                    GuestTransfer created = service.guestFactory.create(sources, relatives, upload, route, text);
                    if (service.stopped
                            || task.isCancelled()
                            || epoch != guestEpoch
                            || service.node != current
                            || transport != current.transportEpoch()) {
                        created.close();
                        service.main.post(() -> done.accept(null));
                        return;
                    }
                    GuestLink link;
                    try {
                        link = GuestLink.prepare(service, created, route, sources);
                    } catch (Exception error) {
                        created.close();
                        throw error;
                    }
                    transferred = true;
                    service.main.post(() -> {
                        if (service.stopped
                                || epoch != guestEpoch
                                || !service.online()
                                || service.node != current
                                || transport != current.transportEpoch()
                                || !sessions.publish(created, link, files, grants)) {
                            link.discard(service);
                            grants.close();
                            sessions.close(created);
                            done.accept(null);
                            return;
                        }
                        if (selection == selectionRevision) clearGuestFiles();
                        done.accept(created);
                    });
                } catch (Exception error) {
                    if (!task.isCancelled() && !service.stopped) service.fail(error);
                    service.main.post(() -> done.accept(null));
                } finally {
                    if (!transferred) grants.close();
                    service.main.post(() -> {
                        if (guestPreparation == task) {
                            guestPreparation = null;
                            preparationGrants = null;
                        }
                    });
                    task.close();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            guestPreparation = null;
            preparationGrants = null;
            grants.close();
            service.showError("临时传输服务已停止，请重新连接");
            done.accept(null);
        }
    }

    SharedFiles sharedFiles() {
        return sharedFiles;
    }

    void closeSharing() {
        sharingEpoch++;
        if (sharedFiles != null) {
            sharedFiles.close();
            sharedFiles = null;
        }
    }

    void stopSharing() {
        closeSharing();
        try {
            new SharedFolderSettings(service).stop();
        } catch (IOException error) {
            service.showError(error.getMessage());
        }
    }

    void restoreSharing() {
        SharedFolderSettings saved = new SharedFolderSettings(service);
        try {
            if (saved.enabled() && !saved.trees().isEmpty()) {
                shareFolders(saved.trees(), ignored -> { });
            }
        } catch (IOException error) {
            service.showError(error.getMessage());
        }
    }

    void shareFolder(Uri tree, Consumer<Boolean> done) {
        try {
            List<Uri> trees = new SharedFolderSettings(service).trees();
            if (!trees.contains(tree)) trees.add(tree);
            shareFolders(trees, done);
        } catch (IOException error) {
            service.showError(error.getMessage());
            done.accept(false);
        }
    }

    void removeSharedFolder(Uri tree, Consumer<Boolean> done) {
        try {
            SharedFolderSettings settings = new SharedFolderSettings(service);
            List<Uri> trees = settings.trees();
            trees.remove(tree);
            if (sharedFiles != null && !trees.isEmpty()) {
                shareFolders(trees, true, done);
                return;
            }
            closeSharing();
            settings.save(trees, false);
            done.accept(true);
        } catch (IOException error) {
            stopSharing();
            service.showError(error.getMessage());
            done.accept(false);
        }
    }

    void shareFolders(List<Uri> folders, Consumer<Boolean> done) {
        shareFolders(folders, false, done);
    }

    private void shareFolders(List<Uri> folders, boolean removing, Consumer<Boolean> done) {
        if (!service.online()) {
            if (removing) stopSharing();
            service.showError("请先连接局域网");
            done.accept(false);
            return;
        }
        List<Uri> trees = new ArrayList<>(new LinkedHashSet<>(folders));
        if (trees.isEmpty() || trees.size() > 20) {
            service.showError("请选择 1–20 个共享文件夹");
            done.accept(false);
            return;
        }
        SharedFiles active = sharedFiles;
        long version = ++sharingEpoch;
        long connection = service.connectionEpoch();
        int port = ToolsHttp.portFor(service.connectedPort());
        service.io.execute(() -> {
            try {
                SharedFolderSettings settings = new SharedFolderSettings(service);
                for (Uri tree : trees) settings.requireGrant(tree);
                if (active != null) {
                    SharedFiles.FolderUpdate update = active.prepareFolders(trees);
                    service.main.post(() -> {
                        if (service.stopped
                                || version != sharingEpoch
                                || connection != service.connectionEpoch()
                                || sharedFiles != active) {
                            done.accept(false);
                            return;
                        }
                        try {
                            update.commit(settings);
                            done.accept(true);
                        } catch (IOException error) {
                            if (removing) stopSharing();
                            service.showError(error.getMessage());
                            done.accept(false);
                        }
                    });
                    return;
                }
                SharedFiles next = service.sharedFactory.create(trees, port);
                service.main.post(() -> {
                    if (service.stopped
                            || version != sharingEpoch
                            || connection != service.connectionEpoch()) {
                        next.close();
                        done.accept(false);
                        return;
                    }
                    try {
                        settings.save(trees, true);
                        sharedFiles = next;
                        done.accept(true);
                    } catch (IOException error) {
                        next.close();
                        service.showError(error.getMessage());
                        done.accept(false);
                    }
                });
            } catch (Exception error) {
                service.main.post(() -> {
                    if (!service.stopped && version == sharingEpoch && connection == service.connectionEpoch()) {
                        if (removing) stopSharing();
                        String reason = active == null ? "共享未开启：" : "共享目录未更新：";
                        service.showError(reason + error.getMessage());
                    }
                    done.accept(false);
                });
            }
        });
    }
}
