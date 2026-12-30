package org.feiqlight.android.core;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** 管理 TCP 监听、连接配额、建连重试、回连协调与信任撤销时的连接清理。 */
final class LanConnectionPool {
    private final LanNode node;
    private final AtomicBoolean transportStopped = new AtomicBoolean();

    LanConnectionPool(LanNode node) {
        this.node = node;
    }

    void ensureListener() throws IOException {
        synchronized (node.gate) {
            if (node.closed || node.tcp != null) return;
            ServerSocket next = new ServerSocket();
            node.tcp = next;
            try {
                if (node.closed) {
                    next.close();
                    node.tcp = null;
                    return;
                }
                // Android/Linux 会保留已关闭 TCP 的 TIME_WAIT；允许重开原端口，不启用 UDP 端口共享。
                next.setReuseAddress(true);
                InetAddress bindHost = InetAddress.getByName(node.loopback ? "127.0.0.1" : "0.0.0.0");
                next.bind(new InetSocketAddress(bindHost, node.port), 4);
                if (node.closed) {
                    next.close();
                    node.tcp = null;
                    return;
                }
            } catch (IOException | RuntimeException error) {
                node.tcp = null;
                next.close();
                throw error;
            }
            Thread accept = new Thread(this::acceptLoop, "feiq-files");
            accept.setDaemon(true);
            accept.start();
        }
    }

    boolean registerConnection(Socket socket, LanNode.ConnectionClass kind, boolean outbound) {
        synchronized (node.gate) {
            if (node.closed) return false;
            if (kind == LanNode.ConnectionClass.DATA) {
                while (node.dataActive >= 12 && !node.idleFileConnections.isEmpty()) {
                    node.fileTransfer.closeFileConnection(node.idleFileConnections.get(0));
                }
            }
            boolean controlFull = kind == LanNode.ConnectionClass.CONTROL
                    && (node.controlActive >= 32 || (outbound && node.outboundControls.size() >= 16));
            boolean dataFull = kind == LanNode.ConnectionClass.DATA && node.dataActive >= 12;
            boolean toolFull = kind == LanNode.ConnectionClass.TOOL && node.toolActive >= 12;
            if (controlFull || dataFull || toolFull) return false;
            node.connections.add(socket);
            node.connectionClasses.put(socket, kind);
            if (kind == LanNode.ConnectionClass.CONTROL) {
                node.controlActive++;
                if (outbound) node.outboundControls.add(socket);
            } else if (kind == LanNode.ConnectionClass.DATA) {
                node.dataActive++;
            } else {
                node.toolActive++;
            }
            return true;
        }
    }

    boolean moveConnection(Socket socket, LanNode.ConnectionClass kind) {
        synchronized (node.gate) {
            LanNode.ConnectionClass previous = node.connectionClasses.get(socket);
            if (node.closed || previous == null) return false;
            if (previous == kind) return true;
            if (kind == LanNode.ConnectionClass.DATA) {
                while (node.dataActive >= 12 && !node.idleFileConnections.isEmpty()) {
                    node.fileTransfer.closeFileConnection(node.idleFileConnections.get(0));
                }
            }
            if ((kind == LanNode.ConnectionClass.DATA && node.dataActive >= 12)
                    || (kind == LanNode.ConnectionClass.TOOL && node.toolActive >= 12)) {
                return false;
            }
            if (previous == LanNode.ConnectionClass.CONTROL) {
                node.controlActive--;
                node.outboundControls.remove(socket);
            } else if (previous == LanNode.ConnectionClass.DATA) {
                node.dataActive--;
            } else {
                node.toolActive--;
            }
            node.connectionClasses.put(socket, kind);
            if (kind == LanNode.ConnectionClass.CONTROL) {
                node.controlActive++;
            } else if (kind == LanNode.ConnectionClass.DATA) {
                node.dataActive++;
            } else {
                node.toolActive++;
            }
            return true;
        }
    }

    void releaseConnection(Socket socket) {
        synchronized (node.gate) {
            LanNode.ConnectionClass kind = node.connectionClasses.remove(socket);
            if (kind == LanNode.ConnectionClass.CONTROL) {
                node.controlActive--;
            } else if (kind == LanNode.ConnectionClass.DATA) {
                node.dataActive--;
            } else if (kind == LanNode.ConnectionClass.TOOL) {
                node.toolActive--;
            }
            node.outboundControls.remove(socket);
            node.connections.remove(socket);
            node.connectionFingerprints.remove(socket);
            node.probeSockets.remove(socket);
        }
    }

    // 系统绑定可能仍持有 gate。先独立停止监听，稍后由 close 在锁内归还连接配额。
    boolean stopListening() {
        if (!transportStopped.compareAndSet(false, true)) return false;
        node.closed = true;
        if (node.security != null) node.security.cancelConfirmations();
        DatagramSocket receiver = node.udp;
        if (receiver != null) receiver.close();
        ServerSocket server = node.tcp;
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) { }
        }
        closeSockets();
        return true;
    }

    private void closeSockets() {
        for (Socket socket : node.connections) LanNode.closeSocket(socket);
        for (Socket socket : node.probeSockets) LanNode.closeSocket(socket);
    }

    void releaseAllLocked() {
        closeSockets();
        for (LanNode.PendingDownload download : node.pendingDownloads) {
            download.ready.countDown();
            download.done.countDown();
        }
        node.pendingDownloads.clear();
        cancelReverseRequests();
        node.connections.clear();
        node.connectionClasses.clear();
        node.outboundControls.clear();
        node.controlActive = 0;
        node.dataActive = 0;
        node.toolActive = 0;
        node.connectionFingerprints.clear();
        node.probeSockets.clear();
        node.discovery.pendingTcpTargets.clear();
    }

    void cancelReverseRequests() {
        node.fileTransfer.closeFileBatches(null);
        node.transportEpoch++;
        node.releaseQueue.removeReleases(LanReleaseQueue.PendingRelease::pause);
        for (LanNode.ReverseRequest request : node.reverseRequests.values()) {
            request.ready.countDown();
        }
        node.reverseRequests.clear();
    }

    Socket connectSocket(
            Socket socket,
            InetSocketAddress target,
            Set<Socket> registered,
            Consumer<Socket> beforeConnect,
            LanNode.PeerConnector connector) throws IOException {
        if (node.loopback && !target.getAddress().isLoopbackAddress()) {
            throw new IOException("测试模式不能访问局域网");
        }
        LanNode.SocketBinding binding = node.socketBinding;
        if (!node.loopback && target.getPort() == node.port && binding != null
                && binding.isLocalAddress(target.getAddress())) {
            throw new LanNode.TransportUnavailableException("目标地址是本机聊天端口，请等待对方重新上线");
        }
        if (!node.loopback && binding != null && !binding.allows(target.getAddress())) {
            binding.bind(socket, target.getAddress());
            throw new IOException("目标不在当前物理局域网或共享子网内");
        }
        int epoch;
        synchronized (node.gate) {
            epoch = node.transportEpoch;
        }
        if (beforeConnect != null) beforeConnect.accept(socket);
        try {
            if (!node.loopback && binding != null) binding.bind(socket, target.getAddress());
            connector.connect(socket, target);
            return socket;
        } catch (IOException failure) {
            // 只重试建连，握手和业务请求不重放；取消、关停及切网不能借重试复活旧任务。
            if (node.closed
                    || socket.isClosed()
                    || node.loopback
                    || binding == null
                    || !binding.shouldRetryWithoutSourceBind(target.getAddress())
                    || !binding.allows(target.getAddress())) {
                throw failure;
            }
            Socket retry = new Socket(Proxy.NO_PROXY);
            synchronized (node.gate) {
                if (node.closed || socket.isClosed() || epoch != node.transportEpoch) {
                    LanNode.closeSocket(retry);
                    throw failure;
                }
                LanNode.ConnectionClass kind = node.connectionClasses.get(socket);
                boolean outbound = node.outboundControls.contains(socket);
                String fingerprint = node.connectionFingerprints.get(socket);
                LanNode.closeSocket(socket);
                registered.remove(socket);
                releaseConnection(socket);
                if (kind == null || !registerConnection(retry, kind, outbound)) {
                    LanNode.closeSocket(retry);
                    throw new LanNode.ConnectionCapacityException();
                }
                registered.add(retry);
                if (fingerprint != null) node.connectionFingerprints.put(retry, fingerprint);
            }
            try {
                // 重新登记传输/待发送/回连的 socket，取消操作必须能关闭第二次连接。
                if (beforeConnect != null) beforeConnect.accept(retry);
                if (node.closed || retry.isClosed()) throw new IOException("连接已取消");
                connector.connect(retry, target);
                return retry;
            } catch (IOException | RuntimeException retryFailure) {
                LanNode.closeSocket(retry);
                synchronized (node.gate) {
                    registered.remove(retry);
                    releaseConnection(retry);
                }
                retryFailure.addSuppressed(failure);
                throw retryFailure;
            }
        }
    }

    Socket secureConnect(
            InetSocketAddress endpoint,
            Consumer<Socket> beforeConnect,
            LanNode.ConnectionClass kind) throws IOException {
        if (node.loopback && !endpoint.getAddress().isLoopbackAddress()) {
            throw new IOException("测试模式不能访问局域网");
        }
        Socket socket = new Socket(Proxy.NO_PROXY);
        synchronized (node.gate) {
            if (node.closed) {
                socket.close();
                throw new IOException("服务已关闭");
            }
            if (!registerConnection(socket, kind, true)) {
                socket.close();
                throw new LanNode.ConnectionCapacityException();
            }
        }
        try {
            socket = connectSocket(
                    socket,
                    endpoint,
                    node.connections,
                    beforeConnect,
                    (active, target) -> active.connect(target, 8000));
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(new byte[] {'F', 'Q', '2', '\n'});
            return socket;
        } catch (IOException | RuntimeException error) {
            socket.close();
            releaseConnection(socket);
            throw error;
        }
    }

    Socket connectPeer(
            LanNode.Peer peer,
            int targetPort,
            LanNode.ConnectCancellation cancellation,
            boolean control) throws IOException {
        Socket direct = new Socket(Proxy.NO_PROXY);
        LanNode.ReverseRequest request = null;
        int epoch = node.transportEpoch();
        String ticket = UUID.randomUUID().toString().replace("-", "");
        AtomicReference<Socket> connecting = new AtomicReference<>(direct);
        LanNode.ConnectionClass kind = control
                ? LanNode.ConnectionClass.CONTROL
                : LanNode.ConnectionClass.TOOL;
        synchronized (node.gate) {
            if (node.closed || cancellation.isCancelled()) {
                direct.close();
                throw new IOException("连接已取消");
            }
            if (!registerConnection(direct, kind, true)) {
                direct.close();
                throw new LanNode.ConnectionCapacityException();
            }
            node.connectionFingerprints.put(direct, peer.fingerprint);
            if (node.security.isTrusted(peer.deviceId, peer.fingerprint)) {
                request = new LanNode.ReverseRequest();
                request.deviceId = peer.deviceId;
                request.fingerprint = peer.fingerprint;
                request.port = targetPort;
                request.direct = direct;
                request.kind = kind;
                node.reverseRequests.put(ticket, request);
            }
        }
        ScheduledFuture<?> nudge = null;
        LanNode.ReverseRequest activeRequest = request;
        cancellation.onCancel(() -> {
            synchronized (node.gate) {
                Socket active = connecting.get();
                LanNode.closeSocket(active);
                releaseConnection(active);
                node.reverseRequests.remove(ticket);
                if (activeRequest != null) {
                    if (activeRequest.client != null) {
                        LanNode.closeSocket(activeRequest.client);
                        releaseConnection(activeRequest.client);
                    }
                    activeRequest.ready.countDown();
                }
            }
        });
        try {
            if (cancellation.isCancelled()) throw new IOException("连接已取消");
            if (request != null) {
                nudge = node.timer.schedule(() -> {
                    synchronized (node.gate) {
                        if (cancellation.isCancelled() || !node.reverseRequests.containsKey(ticket)) {
                            return;
                        }
                    }
                    try {
                        if (!cancellation.isCancelled()) node.probe(peer.endpoint);
                    } catch (IOException ignored) {
                    }
                }, 150, TimeUnit.MILLISECONDS);
            }
            boolean[] attempted = {false};
            IOException failure = null;
            try {
                InetSocketAddress target = new InetSocketAddress(peer.endpoint.getAddress(), targetPort);
                direct = connectSocket(
                        direct,
                        target,
                        node.connections,
                        s -> {
                            attempted[0] = true;
                            synchronized (node.gate) {
                                Socket previous = connecting.getAndSet(s);
                                if (previous != s) node.connectionFingerprints.remove(previous);
                                node.connectionFingerprints.put(s, peer.fingerprint);
                                if (cancellation.isCancelled()) {
                                    LanNode.closeSocket(s);
                                    releaseConnection(s);
                                    throw new UncheckedIOException(new IOException("连接已取消"));
                                }
                                if (activeRequest != null) {
                                    activeRequest.direct = s;
                                    if (activeRequest.client != null) LanNode.closeSocket(s);
                                }
                            }
                        },
                        (active, addr) -> node.peerConnector.connect(active, addr));
            } catch (IOException error) {
                if (!attempted[0]) throw error;
                failure = error;
            }
            if (cancellation.isCancelled()) throw new IOException("连接已取消");
            if (failure == null) {
                synchronized (node.gate) {
                    node.reverseRequests.remove(ticket);
                    if (request == null || request.client == null) {
                        direct.setSoTimeout(45000);
                        return direct;
                    }
                }
            }
            direct.close();
            releaseConnection(direct);
            if (request == null) throw new IOException("无法连接对方", failure);
            try {
                if (!request.ready.await(8, TimeUnit.SECONDS)) {
                    throw new IOException("无法连接对方，请确认双方已升级并允许局域网连接", failure);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("连接已取消", interrupted);
            }
            synchronized (node.gate) {
                if (epoch != node.transportEpoch) throw new IOException("网络已切换，连接已中断");
                if (cancellation.isCancelled() || node.closed) throw new IOException("连接已取消");
                if (!node.security.isTrusted(request.deviceId, request.fingerprint)) {
                    throw new SecureIdentity.TrustException("设备信任已撤销");
                }
                if (request.atCapacity) throw new LanNode.ConnectionCapacityException();
                if (request.client == null) throw new IOException("对方未建立回连，请等待设备重新上线");
                node.connectionFingerprints.put(request.client, peer.fingerprint);
            }
            request.client.setSoTimeout(45000);
            return request.client;
        } catch (IOException | RuntimeException error) {
            LanNode.closeSocket(direct);
            releaseConnection(direct);
            synchronized (node.gate) {
                if (request != null && request.client != null) {
                    LanNode.closeSocket(request.client);
                    releaseConnection(request.client);
                }
            }
            throw error;
        } finally {
            cancellation.detach();
            if (nudge != null) nudge.cancel(false);
            synchronized (node.gate) {
                node.reverseRequests.remove(ticket);
            }
        }
    }

    void serveReverse(
            InetSocketAddress endpoint,
            int servicePort,
            String ticket,
            String id,
            String fingerprint,
            int epoch) {
        int sharePort = node.port == 65535 ? 65534 : node.port + 1;
        int phonePort = node.port >= 65534 ? node.port - 2 : node.port + 2;
        if (servicePort != node.port && servicePort != sharePort && servicePort != phonePort) return;
        Socket socket = new Socket(Proxy.NO_PROXY);
        LanNode.ConnectionClass kind = servicePort == node.port
                ? LanNode.ConnectionClass.CONTROL
                : LanNode.ConnectionClass.TOOL;
        synchronized (node.gate) {
            if (node.closed
                    || epoch != node.transportEpoch
                    || !node.security.isTrusted(id, fingerprint)
                    || !registerConnection(socket, kind, true)) {
                LanNode.closeSocket(socket);
                return;
            }
            node.connectionFingerprints.put(socket, fingerprint);
        }
        boolean handedOff = false;
        try {
            socket = connectSocket(
                    socket,
                    endpoint,
                    node.connections,
                    s -> {
                        synchronized (node.gate) {
                            if (epoch != node.transportEpoch
                                    || !node.security.isTrusted(id, fingerprint)) {
                                LanNode.closeSocket(s);
                                throw new UncheckedIOException(
                                        new IOException("连接已取消或设备信任已撤销"));
                            }
                        }
                    },
                    (active, target) -> active.connect(target, 8000));
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("FQR\n" + ticket).getBytes(StandardCharsets.US_ASCII));
            if (servicePort == node.port) handedOff = dispatchConnection(socket);
            else node.security.acceptReverse(servicePort, socket);
        } catch (IOException | RuntimeException ignored) {
        } finally {
            if (!handedOff) {
                LanNode.closeSocket(socket);
                releaseConnection(socket);
            }
        }
    }

    void transportRevoked(String fingerprint) {
        Set<Socket> closing = new HashSet<>();
        List<Runnable> notices = new ArrayList<>();
        List<CountDownLatch> signals = new ArrayList<>();
        synchronized (StoredOffers.writer) {
            boolean removed = false;
            synchronized (node.gate) {
                node.releaseQueue.removeReleases(item -> fingerprint.equals(item.fingerprint));
                for (Map.Entry<Socket, String> entry : node.connectionFingerprints.entrySet()) {
                    if (fingerprint.equals(entry.getValue())) {
                        closing.add(entry.getKey());
                        releaseConnection(entry.getKey());
                    }
                }
                for (LanNode.Pending item : new ArrayList<>(node.pending.values())) {
                    if (!fingerprint.equals(item.fingerprint)) continue;
                    item.canceled = true;
                    node.pending.remove(item.message.number);
                    if (item.connectingSocket != null) {
                        closing.add(item.connectingSocket);
                        item.connectingSocket = null;
                    }
                    SendRetry.MANUAL.set(item.message, "设备信任已撤销，未确认送达");
                    LanNode.Message snapshot = item.message.copy();
                    notices.add(() -> node.listener.message(item.peer, snapshot, true));
                }
                for (LanNode.PendingDownload download : node.pendingDownloads) {
                    if (!fingerprint.equals(download.fingerprint)) continue;
                    if (download.directSocket != null) closing.add(download.directSocket);
                    if (download.pushedClient != null) closing.add(download.pushedClient);
                    signals.add(download.ready);
                    signals.add(download.done);
                }
                Iterator<LanNode.Offer> grants = node.offers.values().iterator();
                while (grants.hasNext()) {
                    LanNode.Offer offer = grants.next();
                    if (!fingerprint.equals(offer.fingerprint)) continue;
                    grants.remove();
                    removed = true;
                    offer.canceled = true;
                    offer.progressVersion++;
                    closing.addAll(offer.activeSockets);
                    offer.activeSockets.clear();
                    offer.activeStreams.clear();
                    if (LanOfferStore.isOfferCompleted(offer)) continue;
                    offer.state = "设备信任已撤销，已停止发送";
                    int percent = offer.percent;
                    notices.add(() -> node.listener.fileProgress(
                            offer.peer, offer.packet, offer.id, percent, "设备信任已撤销，已停止发送", 0));
                }
                for (LanNode.FileConnection idle : new ArrayList<>(node.idleFileConnections)) {
                    if (!fingerprint.equals(idle.fingerprint)) continue;
                    node.idleFileConnections.remove(idle);
                    if (idle.idleTimeout != null) idle.idleTimeout.cancel(false);
                    closing.add(idle.raw);
                    closing.add(idle.tls);
                    node.fileBatchPeers.remove(idle.raw);
                    releaseConnection(idle.raw);
                }
                Iterator<LanNode.ReverseRequest> requests = node.reverseRequests.values().iterator();
                while (requests.hasNext()) {
                    LanNode.ReverseRequest request = requests.next();
                    if (!fingerprint.equals(request.fingerprint)) continue;
                    closing.add(request.direct);
                    releaseConnection(request.direct);
                    if (request.client != null) {
                        closing.add(request.client);
                        releaseConnection(request.client);
                    }
                    signals.add(request.ready);
                    requests.remove();
                }
            }
            for (Socket socket : closing) LanNode.closeSocket(socket);
            for (CountDownLatch signal : signals) signal.countDown();
            if (removed) {
                try {
                    node.offerStore.saveOffers();
                } catch (IOException error) {
                    node.listener.error("信任已撤销，邀请快照清理失败：" + error.getMessage());
                }
            }
        }
        if (!node.closed) {
            for (Runnable notice : notices) notice.run();
        }
    }

    private void acceptLoop() {
        while (!node.closed && node.tcp != null && !node.tcp.isClosed()) {
            try {
                Socket client = node.tcp.accept();
                if (!registerConnection(client, LanNode.ConnectionClass.CONTROL, false)) {
                    client.close();
                    continue;
                }
                if (!node.loopback && node.socketBinding != null) {
                    try {
                        node.socketBinding.bindAccepted(client);
                    } catch (IOException ignored) {
                    }
                }
                try {
                    node.controlWorkers.execute(() -> dispatchConnection(client));
                } catch (RejectedExecutionException rejected) {
                    releaseConnection(client);
                    client.close();
                }
            } catch (IOException error) {
                if (!node.closed && node.tcp != null && !node.tcp.isClosed()) {
                    node.listener.error("文件监听失败：" + error.getMessage());
                }
            }
        }
    }

    private boolean dispatchConnection(Socket client) {
        boolean handedOff = false;
        try {
            if (node.closed) return false;
            if (!node.loopback
                    && node.socketBinding != null
                    && !node.socketBinding.allows(client.getInetAddress())) {
                return false;
            }
            RequestInput prefix = new RequestInput(client);
            prefix.begin(5000);
            if (prefix.read() != 'F' || prefix.read() != 'Q') return false;
            int operation = prefix.read();
            if (prefix.read() != '\n') return false;
            if (operation == 'D') {
                node.discovery.serveDiscovery(client, prefix);
            } else if (operation == '2' && node.security != null) {
                handedOff = node.sessions.serveSecure(client);
            } else if (operation == 'R' && node.security != null) {
                handedOff = acceptReverse(client, prefix);
            }
        } catch (IOException | RuntimeException ignored) {
        } finally {
            if (!handedOff) {
                LanNode.closeSocket(client);
                releaseConnection(client);
            }
        }
        return handedOff;
    }

    private boolean acceptReverse(Socket socket, InputStream input) throws IOException {
        byte[] bytes = new byte[32];
        new DataInputStream(input).readFully(bytes);
        String ticket = new String(bytes, StandardCharsets.US_ASCII);
        synchronized (node.gate) {
            LanNode.ReverseRequest request = node.reverseRequests.get(ticket);
            if (request == null || !node.security.isTrusted(request.deviceId, request.fingerprint)) {
                return false;
            }
            node.reverseRequests.remove(ticket);
            releaseConnection(request.direct);
            if (moveConnection(socket, request.kind)) {
                request.client = socket;
                node.connectionFingerprints.put(socket, request.fingerprint);
                LanNode.closeSocket(request.direct);
            } else {
                request.atCapacity = true;
            }
            request.ready.countDown();
            return request.client != null;
        }
    }
}
