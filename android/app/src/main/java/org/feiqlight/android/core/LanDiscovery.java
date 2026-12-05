package org.feiqlight.android.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 管理 UDP/TCP 发现、切网重建、心跳复核与入站协议报文分发。 */
final class LanDiscovery {
    private static final class ProbeCooldown {
        int failures;
        long next;
    }

    private final LanNode node;
    // Android/旧 JDK 的 receive() 持有 socket 自身监视器；发送绝不能争用这把阻塞锁。
    private final Object udpSendGate = new Object();
    private final AtomicBoolean networkDirty = new AtomicBoolean();
    private final Set<InetSocketAddress> remembered = new LinkedHashSet<>();
    private final Map<String, Long> seen = new LinkedHashMap<>();
    final Set<InetSocketAddress> pendingTcpTargets = new LinkedHashSet<>();
    private final Set<InetSocketAddress> activeTcpProbes = new HashSet<>();
    private final Map<InetSocketAddress, ProbeCooldown> probeCooldowns = new HashMap<>();
    private final Semaphore probeSlots = new Semaphore(4);
    private final ExecutorService coldProbeWorkers = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "feiq-cold-probe");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicBoolean tcpFallbackScheduled = new AtomicBoolean();
    private volatile long fastRefreshUntil;
    private volatile long verifyFrom = System.nanoTime();
    private volatile String networkStatus = "网络已断开，等待 Wi-Fi、热点或以太网恢复";
    private volatile long refreshAt;
    private long lastMaintenance = System.currentTimeMillis();

    LanDiscovery(LanNode node) { this.node = node; }
    String networkStatus() { return networkStatus; }

    static InetSocketAddress endpoint(String text) throws IOException {
        String[] parts = text.trim().split(":", -1);
        if (parts.length > 2) throw new IOException("请输入 IPv4 地址，可附加 :端口");
        String[] octets = parts[0].split("\\.", -1);
        if (octets.length != 4) throw new IOException("请输入完整 IPv4 地址");
        byte[] ip = new byte[4];
        try {
            for (int i = 0; i < 4; i++) {
                if (!octets[i].matches("[0-9]{1,3}")) throw new NumberFormatException();
                int value = Integer.parseInt(octets[i]);
                if (value > 255) throw new NumberFormatException();
                ip[i] = (byte) value;
            }
            int parsedPort = parts.length == 2 ? Integer.parseInt(parts[1]) : 2425;
            if (parsedPort < 1024 || parsedPort > 65535) throw new NumberFormatException();
            InetAddress address = InetAddress.getByAddress(ip);
            if (address.isAnyLocalAddress() || address.isMulticastAddress() || (ip[0] & 255) == 255) {
                throw new NumberFormatException();
            }
            return new InetSocketAddress(address, parsedPort);
        } catch (IllegalArgumentException error) {
            throw new IOException("IPv4 地址或端口无效");
        }
    }

    void networkState(boolean available, String reason) {
        if (node.closed || (node.networkAvailable == available && networkStatus.equals(reason))) return;
        node.networkAvailable = available;
        networkStatus = reason;
        node.listener.networkStateChanged(available, reason);
    }

    void networkChanged() {
        if (node.closed) return;
        LanNode.SocketBinding binding = node.socketBinding;
        if (binding != null) binding.changed();
        fastRefreshUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        if (networkDirty.compareAndSet(false, true)) {
            try {
                node.timer.execute(this::tick);
            } catch (RejectedExecutionException ignored) { }
        }
    }

    void revalidate() {
        long now = System.nanoTime();
        verifyFrom = now;
        synchronized (node.gate) {
            for (LanNode.Peer peer : node.peers.values()) {
                if (!peer.online) peer.misses = 0;
                if (peer.misses == 0) peer.probed = now - node.heartbeatRetry;
            }
        }
        if (networkDirty.compareAndSet(false, true)) {
            try {
                node.timer.execute(this::tick);
            } catch (RejectedExecutionException ignored) { }
        }
    }

    void switchNetwork(Object key) throws IOException {
        synchronized (StoredOffers.writer) {
            synchronized (node.gate) {
                if (node.closed || (Objects.equals(key, node.networkKey) && (key == null || node.udp != null))) return;
            }
            node.offerStore.flushOfferCompletions();
            synchronized (node.gate) {
                if (node.closed || (Objects.equals(key, node.networkKey) && (key == null || node.udp != null))) return;
                if (node.security != null) node.security.cancelConfirmations();
                synchronized (udpSendGate) {
                    DatagramSocket old = node.udp;
                    node.udp = null;
                    node.networkKey = null;
                    if (old != null) old.close();
                    // 旧网的在线证据、重发和文件授权不能带到新网；已落盘的接收断点保留。
                    for (LanNode.Peer peer : node.peers.values()) {
                        peer.online = false;
                        peer.misses = 0;
                        peer.nextSync = null;
                    }
                    for (LanNode.Pending item : node.pending.values()) {
                        item.message.state = "网络已切换，未确认送达";
                        node.listener.message(item.peer, item.message.copy(), true);
                    }
                    node.pending.clear();
                    for (Socket socket : new ArrayList<>(node.connections)) {
                        LanNode.closeSocket(socket);
                        node.releaseConnection(socket);
                    }
                    for (LanNode.PendingDownload download : node.pendingDownloads) {
                        download.ready.countDown();
                        download.done.countDown();
                    }
                    node.pendingDownloads.clear();
                    node.pool.cancelReverseRequests();
                    pendingTcpTargets.clear();
                    probeCooldowns.clear();
                    node.listener.networkReset();
                    node.listener.peersChanged();
                    networkState(false, "网络已断开，等待 Wi-Fi、热点或以太网恢复");
                    if (key == null) return;
                    DatagramSocket next = new DatagramSocket(null);
                    // 先登记正在绑定的 socket，服务销毁时也能立即释放它；发送仍由 udpSendGate 串行。
                    node.udp = next;
                    try {
                        if (node.closed) {
                            next.close();
                            node.udp = null;
                            return;
                        }
                        next.setReuseAddress(false);
                        next.setBroadcast(!node.loopback);
                        InetAddress host = InetAddress.getByName(node.loopback ? "127.0.0.1" : "0.0.0.0");
                        next.bind(new InetSocketAddress(host, node.port));
                        // Network.bindSocket 会访问 socket 监视器，必须在 receive 开始前完成，不能重绑阻塞中的旧 socket。
                        if (!node.loopback && node.socketBinding != null) {
                            try {
                                node.socketBinding.bind(next);
                            } catch (IOException failure) {
                                node.udp = null;
                                next.close();
                                networkState(false, failure.getMessage());
                                return;
                            }
                        }
                        if (node.closed) {
                            next.close();
                            node.udp = null;
                            return;
                        }
                        node.networkKey = key;
                        Thread rx = new Thread(() -> receiveLoop(next), "feiq-udp");
                        rx.setDaemon(true);
                        rx.start();
                    } catch (IOException | RuntimeException error) {
                        node.udp = null;
                        next.close();
                        throw error;
                    }
                }
            }
        }
    }

    byte[] withPort(byte[] bytes) {
        byte[] suffix = ("FQPORT=" + node.port + "\0").getBytes(StandardCharsets.US_ASCII);
        byte[] wire = Arrays.copyOf(bytes, bytes.length + suffix.length);
        System.arraycopy(suffix, 0, wire, bytes.length, suffix.length);
        return wire;
    }

    void send(byte[] bytes, InetSocketAddress to) throws IOException {
        if (!(to.getAddress() instanceof Inet4Address)
                || (node.loopback && !to.getAddress().isLoopbackAddress())) {
            throw new IOException("无效的目标地址");
        }
        synchronized (udpSendGate) {
            if (node.closed || node.udp == null) throw new IOException(networkStatus);
            if (!node.loopback && node.socketBinding != null && !node.socketBinding.allows(to.getAddress())) {
                throw new IOException("目标不在当前局域网内，请重新发现设备");
            }
            byte[] wire = withPort(bytes);
            if (!node.loopback && node.socketBinding != null) {
                node.socketBinding.send(node.udp, wire, to);
            } else {
                node.udp.send(new DatagramPacket(wire, wire.length, to));
            }
        }
    }

    boolean routeAllowed(InetAddress address) {
        if (!(address instanceof Inet4Address)) return false;
        if (node.loopback) return address.isLoopbackAddress();
        if (node.socketBinding == null) return true;
        try {
            return node.socketBinding.allows(address);
        } catch (IOException error) {
            return false;
        }
    }

    void probe(InetSocketAddress to, boolean broadcast, boolean urgent) throws IOException {
        IOException udpFailure = null;
        try {
            int flags = Protocol.ENTRY | Protocol.CAP_UTF8 | Protocol.FILE;
            send(node.encode(flags, Protocol.field(node.nickname), Protocol.field(node.group)), to);
        } catch (IOException error) {
            udpFailure = error;
        }
        if (!broadcast && node.started && node.heartbeatRetry >= TimeUnit.SECONDS.toNanos(1)
                && routeAllowed(to.getAddress())) {
            synchronized (node.gate) {
                if (urgent) probeCooldowns.remove(to);
                ProbeCooldown cooldown = probeCooldowns.get(to);
                if (cooldown != null && System.nanoTime() - cooldown.next < 0) {
                    if (udpFailure != null) throw udpFailure;
                    return;
                }
                if (!node.closed && node.udp != null
                        && (pendingTcpTargets.size() < 256 || pendingTcpTargets.contains(to))) {
                    pendingTcpTargets.add(to);
                    scheduleTcpFallback();
                    return;
                }
            }
        }
        if (udpFailure != null) throw udpFailure;
    }

    void rememberEndpoints(Collection<InetSocketAddress> endpoints) {
        synchronized (node.gate) {
            for (InetSocketAddress endpoint : endpoints) {
                if (remembered.size() >= 2000) break;
                if (endpoint != null && endpoint.getAddress() instanceof Inet4Address
                        && endpoint.getPort() >= 1024
                        && (!node.loopback || endpoint.getAddress().isLoopbackAddress())) {
                    remembered.add(endpoint);
                }
            }
        }
    }

    void refresh() throws IOException {
        revalidate();
        fastRefreshUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        refreshNow(true);
    }

    void refreshNow(boolean urgent) throws IOException {
        synchronized (node) {
            if (node.closed || !node.started) return;
            refreshAt = System.nanoTime();
            Object key = node;
            if (!node.loopback && node.socketBinding != null) {
                node.socketBinding.changed();
                try {
                    key = node.socketBinding.networkKey();
                } catch (IOException error) {
                    switchNetwork(null);
                    networkState(false, error.getMessage());
                    return;
                }
            }
            String transport = "TCP";
            try {
                node.pool.ensureListener();
                transport = "UDP";
                switchNetwork(key);
            } catch (IOException error) {
                switchNetwork(null);
                fastRefreshUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                // 升级后的端口释放、切网和 VPN 初始化可能短暂失败，保留服务等待恢复。
                String prefix = error instanceof BindException
                        ? "本地 " + transport + " 端口 " + node.port + " 暂不可用，正在重试："
                        : "局域网暂不可用，正在重试：";
                networkState(false, prefix + error.getMessage());
                return;
            }
            if (key == null) {
                networkState(false, "网络已断开，等待 Wi-Fi、热点或以太网恢复");
                return;
            }
            if (node.udp == null) return;
            Set<InetAddress> addresses = new HashSet<>();
            if (!node.loopback) {
                Collection<InetAddress> physical;
                try {
                    physical = node.socketBinding == null ? null : node.socketBinding.broadcasts();
                } catch (IOException error) {
                    switchNetwork(null);
                    networkState(false, error.getMessage());
                    return;
                }
                if (physical == null) throw new IOException("未配置物理局域网，已停止广播");
                addresses.addAll(physical);
            }
            boolean broadcastSent = node.loopback;
            for (InetAddress address : addresses) {
                try {
                    probe(new InetSocketAddress(address, node.port), true, false);
                    broadcastSent = true;
                } catch (IOException ignored) { }
            }
            Set<InetSocketAddress> targets;
            synchronized (node.gate) {
                targets = new LinkedHashSet<>(remembered);
                // 发现补包不改心跳计时；连续刷新既不能推迟判离线，也不能重复累计尚未超时的探测。
                for (LanNode.Peer peer : node.peers.values()) targets.add(peer.endpoint);
            }
            for (InetSocketAddress target : targets) {
                try {
                    probe(target, false, urgent);
                } catch (IOException ignored) { }
            }
            networkState(true, broadcastSent ? "" : "广播受限，可手动添加 IP");
        }
    }

    private boolean isSelf(Protocol.Packet packet, InetSocketAddress from) {
        int replyPort = packet.replyPort > 0 ? packet.replyPort : from.getPort();
        return (node.deviceId != null && node.deviceId.equals(packet.deviceId))
                || (packet.login.equals(node.login) && packet.host.equals(node.host) && replyPort == node.port);
    }

    private void receiveLoop(DatagramSocket source) {
        byte[] buffer = new byte[60001];
        while (!node.closed && !source.isClosed()) {
            try {
                DatagramPacket datagram = new DatagramPacket(buffer, buffer.length);
                source.receive(datagram);
                if (!node.loopback && node.socketBinding != null
                        && !node.socketBinding.allows(datagram.getAddress())) {
                    continue;
                }
                Protocol.Packet packet = Protocol.parse(Arrays.copyOf(datagram.getData(), datagram.getLength()));
                if (packet == null || !(datagram.getAddress() instanceof Inet4Address)) continue;
                InetSocketAddress sender = new InetSocketAddress(datagram.getAddress(), datagram.getPort());
                if (isSelf(packet, sender)) continue;
                synchronized (node.gate) {
                    if (source == node.udp) {
                        probeCooldowns.keySet().removeIf(t -> t.getAddress().equals(datagram.getAddress()));
                        node.handle(packet, sender);
                    }
                }
            } catch (IOException error) {
                if (!node.closed && source == node.udp) {
                    networkChanged();
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException stop) {
                        return;
                    }
                }
            } catch (RuntimeException error) {
                if (!node.closed) node.listener.error("消息处理失败：" + error.getMessage());
            }
        }
    }

    LanNode.Peer upsertPeer(Protocol.Packet p, InetSocketAddress from, boolean authenticated) {
        synchronized (node.gate) {
            if (node.closed) return null;
            String pin = node.security == null ? null : node.security.trustedFingerprint(p.deviceId);
            if ((authenticated && pin == null) || (pin != null && !pin.equals(p.fingerprint))) return null;
            LanNode.Peer peer = new LanNode.Peer(from, p.login, p.host, p.login, "我的局域网");
            LanNode.Peer existing = null;
            if (p.deviceId != null) {
                for (LanNode.Peer candidate : node.peers.values()) {
                    if (p.deviceId.equals(candidate.deviceId)) {
                        existing = candidate;
                        break;
                    }
                }
            }
            if (pin != null && !authenticated) {
                if (p.mode() == Protocol.EXIT) return null;
                if (existing != null && p.avatar != null && !p.avatar.equals(existing.avatar)
                        && existing.avatarDigest != null
                        && existing.avatarDigest.equals(
                                SecureIdentity.hash(p.avatar.getBytes(StandardCharsets.UTF_8)))) {
                    existing.avatar = p.avatar;
                    node.listener.peersChanged();
                }
                peer.deviceId = p.deviceId;
                peer.fingerprint = pin;
                peer.avatar = p.avatar;
                peer.utf8 = true;
                node.sessions.scheduleSync(peer, existing != null && !existing.endpoint.equals(from));
                return peer;
            }
            if (existing == null) {
                for (LanNode.Peer candidate : node.peers.values()) {
                    if (candidate.endpoint.equals(from) && candidate.login.equals(p.login)
                            && (p.deviceId == null || candidate.deviceId == null
                                || candidate.deviceId.equals(p.deviceId))) {
                        existing = candidate;
                        break;
                    }
                }
            }
            // 地址兼容只用于旧联系人，缺少身份的明文不能进入已配对会话。
            if (node.security != null && existing != null) {
                String existingPin = node.security.trustedFingerprint(existing.deviceId);
                if (existingPin != null
                        && (!Objects.equals(p.deviceId, existing.deviceId)
                            || !existingPin.equals(p.fingerprint))) {
                    return null;
                }
            }
            peer.deviceId = p.deviceId;
            if (existing != null) {
                peer = existing;
            } else {
                if (node.peers.size() >= 1000) return null;
                node.peers.put(peer.id(), peer);
            }
            // 旧会话保留本地主键，历史、草稿和已下载文件路径无需破坏性迁移。
            peer.conversationId = peer.id();
            if (p.deviceId != null) peer.deviceId = p.deviceId;
            peer.endpoint = from;
            peer.login = p.login;
            peer.host = p.host;
            if (p.mode() == Protocol.ENTRY || p.mode() == Protocol.ANSWER || p.mode() == Protocol.ABSENCE) {
                peer.fingerprint = p.fingerprint;
                if (authenticated) peer.avatarDigest = p.avatarDigest;
                if (p.avatar != null) peer.avatar = p.avatar;
                peer.name = p.body.trim().isEmpty() ? p.login : Protocol.prefix(p.body, 128);
                if (authenticated || !p.extra.trim().isEmpty() || existing == null) {
                    peer.group = Protocol.prefix(p.extra, 128);
                }
            } else if (p.fingerprint != null) {
                peer.fingerprint = p.fingerprint;
            }
            peer.utf8 |= (p.command & (Protocol.UTF8 | Protocol.CAP_UTF8)) != 0;
            peer.online = p.mode() != Protocol.EXIT;
            peer.lastSeen = System.nanoTime();
            peer.misses = 0;
            node.listener.peersChanged();
            return peer;
        }
    }

    void handle(Protocol.Packet p, InetSocketAddress from, boolean secure) throws IOException {
        if (secure && p.mode() == Protocol.RELEASE && p.body.startsWith("cancel:")) {
            Protocol.Cancellation cancellation = Protocol.parseCancellation(p.body);
            if (cancellation == null) return;
            LanNode.Peer sender = null;
            synchronized (node.gate) {
                if (node.closed || !node.security.isTrusted(p.deviceId, p.fingerprint)) return;
                for (LanNode.Peer peer : node.peers.values()) {
                    if (Objects.equals(peer.deviceId, p.deviceId)
                            && Objects.equals(peer.fingerprint, p.fingerprint)) {
                        sender = peer;
                        break;
                    }
                }
            }
            if (sender != null) {
                if (cancellation.fileId == null) node.listener.offerCanceled(sender, cancellation.packet);
                else node.listener.offerFileCanceled(sender, cancellation.packet, cancellation.fileId);
            }
            return;
        }
        if (node.closed) return;
        boolean discovery = p.mode() == Protocol.ENTRY || p.mode() == Protocol.ANSWER
                || p.mode() == Protocol.ABSENCE || p.mode() == Protocol.EXIT;
        if (!discovery && !(secure && (p.mode() == Protocol.MESSAGE || p.mode() == Protocol.RELEASE))) {
            return;
        }
        if (p.mode() == Protocol.RELEASE) {
            node.offerStore.handleRelease(p);
            return;
        }
        synchronized (node.gate) {
            LanNode.Peer peer = upsertPeer(p, from, secure);
            if (peer == null) return;
            if (p.mode() == Protocol.ENTRY) {
                try {
                    int flags = Protocol.ANSWER | Protocol.FILE | Protocol.CAP_UTF8
                            | (peer.utf8 ? Protocol.UTF8 : 0);
                    send(node.encode(flags, Protocol.field(node.nickname), Protocol.field(node.group)), from);
                } catch (IOException ignored) { }
            }
            if (p.mode() != Protocol.MESSAGE) return;
            String key = peer.id() + ":" + p.number;
            if (seen.containsKey(key)) return;
            if (seen.size() >= 8192) seen.remove(seen.keySet().iterator().next());
            seen.put(key, System.nanoTime());
            LanNode.Message message = new LanNode.Message();
            message.number = p.number;
            message.time = System.currentTimeMillis();
            message.text = p.body;
            message.state = "已收到";
            if (p.replyPacket > 0
                    && (Objects.equals(p.replyDeviceId, node.deviceId)
                        || Objects.equals(p.replyDeviceId, peer.deviceId))) {
                message.replyPacket = p.replyPacket;
                message.replyOutgoing = Objects.equals(p.replyDeviceId, node.deviceId);
            }
            if ((p.command & Protocol.FILE) != 0) message.files = Protocol.parseFiles(p.extra);
            node.listener.message(peer, message, false);
        }
    }

    void tick() {
        if (node.closed) return;
        try {
            long now = System.nanoTime();
            boolean changed = false;
            List<InetSocketAddress> probes = new ArrayList<>();
            List<LanNode.Peer> syncTargets = new ArrayList<>();
            List<LanNode.Peer> idleTargets = new ArrayList<>();
            long wall = System.currentTimeMillis();
            if (!node.loopback && wall - lastMaintenance > 30000) {
                switchNetwork(null);
                networkDirty.set(true);
            }
            lastMaintenance = wall;
            boolean dirty = networkDirty.getAndSet(false);
            long interval = now - fastRefreshUntil < 0
                    ? TimeUnit.SECONDS.toNanos(1)
                    : TimeUnit.SECONDS.toNanos(node.networkAvailable ? 30 : 3);
            if (dirty || now - refreshAt >= interval) refreshNow(dirty);
            List<LanNode.Offer> expired = new ArrayList<>();
            synchronized (node.gate) {
                Iterator<LanNode.Pending> it = node.pending.values().iterator();
                while (it.hasNext()) {
                    LanNode.Pending item = it.next();
                    if (item.canceled || item.sending.get() || item.transmitting.get()
                            || item.delivered || now - item.last < TimeUnit.SECONDS.toNanos(2)) {
                        continue;
                    }
                    if (item.attempts >= 4) {
                        it.remove();
                        item.message.state = "未确认送达，请检查网络后重发";
                        node.listener.message(item.peer, item.message.copy(), true);
                    }
                }
                seen.entrySet().removeIf(entry -> now - entry.getValue() > TimeUnit.MINUTES.toNanos(10));
                node.offers.entrySet().removeIf(entry -> {
                    LanNode.Offer offer = entry.getValue();
                    if (offer.expires >= now || !offer.activeSockets.isEmpty()) return false;
                    offer.canceled = true;
                    expired.add(offer);
                    return true;
                });
                // 切网不会发送退出通知；只按实际发出且未获回应的探测判离线，休眠或计时器延后不会误判。
                long verify = verifyFrom;
                for (LanNode.Peer peer : node.peers.values()) {
                    if (!peer.online) {
                        if (node.networkAvailable && now - peer.probed >= node.heartbeatRetry) {
                            peer.probed = now;
                            probes.add(peer.endpoint);
                        }
                        continue;
                    }
                    if (node.security != null && node.heartbeatRetry >= TimeUnit.SECONDS.toNanos(1)
                            && peer.deviceId != null && peer.fingerprint != null
                            && node.security.isTrusted(peer.deviceId, peer.fingerprint)) {
                        boolean hasWork = node.pending.values().stream()
                                        .anyMatch(item -> peer.deviceId.equals(item.deviceId))
                                || node.pendingDownloads.stream()
                                        .anyMatch(item -> peer.deviceId.equals(item.deviceId))
                                || node.pendingReleases.values().stream()
                                        .anyMatch(item -> peer.deviceId.equals(item.deviceId))
                                || node.reverseRequests.values().stream()
                                        .anyMatch(item -> peer.deviceId.equals(item.deviceId));
                        if (hasWork) syncTargets.add(peer);
                        else if (LanSecureSession.idleSyncDue(peer, now)) idleTargets.add(peer);
                    }
                    boolean verifying = peer.lastSeen - verify < 0;
                    if ((!verifying && now - peer.lastSeen < node.heartbeatIdle)
                            || now - peer.probed < node.heartbeatRetry) {
                        continue;
                    }
                    if (peer.misses >= (verifying ? node.verifyMisses : node.idleMisses)) {
                        peer.online = false;
                        peer.misses = 0;
                        changed = true;
                    } else {
                        peer.probed = now;
                        peer.misses++;
                        probes.add(peer.endpoint);
                    }
                }
            }
            for (LanNode.Offer offer : expired) node.offerStore.endOffer(offer, "邀请已过期，请重新发送");
            node.sessions.schedulePending();
            for (InetSocketAddress target : probes) {
                try {
                    probe(target, false, false);
                } catch (IOException ignored) { }
            }
            for (LanNode.Peer target : syncTargets) node.sessions.scheduleSync(target);
            for (LanNode.Peer target : idleTargets) node.sessions.scheduleSync(target, false, true);
            node.releaseQueue.retryReleases();
            if (changed) node.listener.peersChanged();
        } catch (IOException | RuntimeException error) {
            if (!node.closed) node.listener.error("网络维护失败：" + error.getMessage());
        }
    }

    private void scheduleTcpFallback() {
        if (node.closed || !node.started || !tcpFallbackScheduled.compareAndSet(false, true)) return;
        try {
            node.timer.schedule(this::runTcpFallback, 150, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException rejected) {
            tcpFallbackScheduled.set(false);
        }
    }

    private void runTcpFallback() {
        tcpFallbackScheduled.set(false);
        if (node.closed || !node.started) return;
        List<InetSocketAddress> batch = new ArrayList<>();
        synchronized (node.gate) {
            if (pendingTcpTargets.isEmpty()) return;
            for (InetSocketAddress target : pendingTcpTargets) {
                if (activeTcpProbes.add(target)) batch.add(target);
            }
            pendingTcpTargets.clear();
        }
        for (InetSocketAddress target : batch) {
            boolean cold;
            int epoch;
            synchronized (node.gate) {
                cold = node.peers.values().stream().noneMatch(peer -> peer.endpoint.equals(target));
                epoch = node.transportEpoch;
            }
            try {
                (cold ? coldProbeWorkers : node.probeWorkers).execute(() -> {
                    boolean acquired = false;
                    try {
                        probeSlots.acquire();
                        acquired = true;
                        synchronized (node.gate) {
                            if (node.closed || epoch != node.transportEpoch) return;
                        }
                        probeTcp(target);
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                    } finally {
                        if (acquired) probeSlots.release();
                        synchronized (node.gate) {
                            activeTcpProbes.remove(target);
                        }
                    }
                });
            } catch (RejectedExecutionException rejected) {
                synchronized (node.gate) {
                    activeTcpProbes.remove(target);
                }
            }
        }
    }

    void probeTcp(InetSocketAddress target) {
        if (node.closed || !node.started) return;
        if (node.loopback && !target.getAddress().isLoopbackAddress()) return;
        try {
            if (!node.loopback && node.socketBinding != null && !node.socketBinding.allows(target.getAddress())) {
                return;
            }
        } catch (IOException ignored) {
            return;
        }
        LanNode.Peer known = null;
        synchronized (node.gate) {
            if (node.closed) return;
            for (LanNode.Peer candidate : node.peers.values()) {
                if (candidate.endpoint.equals(target)) {
                    known = candidate;
                    break;
                }
            }
            long now = System.nanoTime();
            ProbeCooldown cooldown = probeCooldowns.get(target);
            if (cooldown != null && now - cooldown.next < 0) return;
            if (known != null && known.online && known.misses == 0
                    && known.lastSeen - verifyFrom >= 0 && now - known.lastSeen < TimeUnit.SECONDS.toNanos(1)) {
                return;
            }
        }
        boolean connected = false;
        boolean discovered = false;
        Socket socket = new Socket(Proxy.NO_PROXY);
        synchronized (node.gate) {
            if (!node.registerConnection(socket, LanNode.ConnectionClass.CONTROL, true)) {
                LanNode.closeSocket(socket);
                return;
            }
            node.probeSockets.add(socket);
        }
        try {
            socket = node.connectSocket(socket, target, node.probeSockets, null, node.discoveryConnector);
            Socket active = socket;
            connected = true;
            active.setSoTimeout(1500);
            OutputStream out = active.getOutputStream();
            out.write(new byte[] {'F', 'Q', 'D', '\n'});
            byte[] hello = node.encode(
                    Protocol.ENTRY | Protocol.CAP_UTF8 | Protocol.FILE,
                    Protocol.field(node.nickname),
                    Protocol.field(node.group));
            SecureIdentity.writeFrame(out, withPort(hello));
            RequestInput input = new RequestInput(active);
            input.begin(1500);
            Protocol.Packet packet = Protocol.parse(SecureIdentity.readFrame(input, 60000));
            if (packet != null && (packet.mode() == Protocol.ANSWER
                    || packet.mode() == Protocol.ENTRY || packet.mode() == Protocol.ABSENCE)) {
                int replyPort = packet.replyPort > 0 ? packet.replyPort : target.getPort();
                InetSocketAddress from = new InetSocketAddress(active.getInetAddress(), replyPort);
                if (!isSelf(packet, from)) {
                    LanNode.Peer latest = upsertPeer(packet, from, false);
                    if (latest != null) {
                        known = latest;
                        discovered = true;
                    }
                }
            }
        } catch (IOException | RuntimeException ignored) {
        } finally {
            LanNode.closeSocket(socket);
            node.releaseConnection(socket);
            synchronized (node.gate) {
                if (discovered) {
                    probeCooldowns.remove(target);
                } else if (!node.closed) {
                    ProbeCooldown cooldown = probeCooldowns.get(target);
                    if (cooldown == null && probeCooldowns.size() < 2000) {
                        cooldown = new ProbeCooldown();
                        probeCooldowns.put(target, cooldown);
                    }
                    if (cooldown != null) {
                        cooldown.failures = Math.min(4, cooldown.failures + 1);
                        cooldown.next = System.nanoTime() + TimeUnit.SECONDS.toNanos(3L << (cooldown.failures - 1));
                    }
                }
            }
        }
        if (connected && !discovered && known != null && node.security != null
                && known.fingerprint != null && node.security.isTrusted(known.deviceId, known.fingerprint)) {
            node.sessions.scheduleSync(known);
        }
    }

    void serveDiscovery(Socket client, InputStream input) throws IOException {
        Protocol.Packet packet = Protocol.parse(SecureIdentity.readFrame(input, 60000));
        if (packet == null || (packet.mode() != Protocol.ENTRY
                && packet.mode() != Protocol.ANSWER && packet.mode() != Protocol.ABSENCE)) {
            return;
        }
        int replyPort = packet.replyPort > 0 ? packet.replyPort : node.port;
        InetSocketAddress from = new InetSocketAddress(client.getInetAddress(), replyPort);
        if (isSelf(packet, from)) return;
        LanNode.Peer peer = upsertPeer(packet, from, false);
        if (peer == null) return;
        if (packet.mode() == Protocol.ENTRY) {
            boolean peerUtf8 = (packet.command & (Protocol.UTF8 | Protocol.CAP_UTF8)) != 0 || peer.utf8;
            int flags = Protocol.ANSWER | Protocol.FILE | Protocol.CAP_UTF8 | (peerUtf8 ? Protocol.UTF8 : 0);
            byte[] answer = node.encode(flags, Protocol.field(node.nickname), Protocol.field(node.group));
            SecureIdentity.writeFrame(client.getOutputStream(), withPort(answer));
        }
    }

    void shutdown() { coldProbeWorkers.shutdownNow(); }
}
