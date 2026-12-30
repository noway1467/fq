package org.feiqlight.android.core;

import java.io.*;
import java.net.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.*;
import javax.net.ssl.SSLSocket;
import org.feiqlight.android.core.LanReleaseQueue.PendingRelease;

/** 无 Android 依赖的通信核心，JVM 测试直接运行 APK 使用的同一份代码。 */
public final class LanNode implements AutoCloseable {
    final LanReleaseQueue releaseQueue = new LanReleaseQueue(this);
    final LanOfferStore offerStore = new LanOfferStore(this);
    final LanFileTransfer fileTransfer = new LanFileTransfer(this);
    final LanSecureSession sessions = new LanSecureSession(this);
    final LanConnectionPool pool = new LanConnectionPool(this);
    final LanDiscovery discovery = new LanDiscovery(this);

    // 不设产品级单文件上限，长度仍受协议和文件系统能力约束。
    public static final long MAX_FILE = Long.MAX_VALUE;
    public static final int MIN_FILE_LIMIT = 100;
    public static final int MAX_FILE_LIMIT = 50000;
    static final int BATCH_FILE_LIMIT = 64;
    static final int BATCH_FILE_IDLE_MILLISECONDS = 1500;
    static final int BATCH_REQUEST_MILLISECONDS = 3000;
    static final int COMPLETED_OFFER_FLUSH_COUNT = 32;
    static final int COMPLETED_OFFER_FLUSH_DELAY = 250;
    static final int[] RELEASE_RETRY_SECONDS = {2, 4, 8, 15};

    public static final class Peer {
        public volatile InetSocketAddress endpoint;
        public volatile String login, host, deviceId, conversationId;
        public volatile String fingerprint, name, group, avatar;
        String avatarDigest;
        public volatile boolean utf8, online;
        public volatile long lastSeen;
        // 仅供在线复核：最近一次单播探测及之后连续未回应次数；初值取创建时刻，nanoTime 原点为负也不会误判。
        volatile long probed = System.nanoTime();
        Long nextSync;
        volatile int misses;

        public Peer(InetSocketAddress endpoint, String login, String host, String name, String group) {
            this.endpoint = endpoint;
            this.login = login;
            this.host = host;
            this.name = name;
            this.group = group;
        }

        public String id() {
            if (conversationId != null) return conversationId;
            if (deviceId != null) return "device:" + deviceId;
            return endpoint.getAddress().getHostAddress() + ":" + endpoint.getPort() + "/" + login;
        }
    }

    public static final class Message {
        public static final String WAITING_TEXT = "等待上线自动发送";
        public static final String STOPPED_TEXT = "已停止自动发送，未确认送达";
        public static final String SOURCE_CHANGED = "原附件已改变，请作为新附件发送";
        public String textRecipient;

        public boolean canRetry() {
            SendRetry policy = SendRetry.of(this);
            return outgoing && (policy == SendRetry.RETRYABLE || policy == SendRetry.MANUAL
                    || policy == SendRetry.LEGACY_IDENTITY);
        }
        public long number, time, replyPacket;
        public String text, state, replySender, replyPreview;
        SendRetry retry;
        String retryLabel;
        public boolean outgoing, replyOutgoing;
        public List<Protocol.Attachment> files = new ArrayList<>();
        // 仅本机发送流程填写，绝不编码进网络报文。
        public List<String> localPaths = new ArrayList<>();
        public Set<Integer> canceledFileIds = new HashSet<>();
        // 冷启动后邀请缓存可能已过期，已保存项仍随原邀请发送，但不再读取本机原件。
        public Set<Integer> savedFileIds = new HashSet<>();

        public Message copy() {
            Message copy = new Message();
            copy.number = number;
            copy.time = time;
            copy.text = text;
            SendRetry.of(this).set(copy, state);
            copy.outgoing = outgoing;
            copy.files = new ArrayList<>(files);
            copy.localPaths = new ArrayList<>(localPaths);
            copy.canceledFileIds = new HashSet<>(canceledFileIds);
            copy.savedFileIds = new HashSet<>(savedFileIds);
            copy.replyPacket = replyPacket;
            copy.replyOutgoing = replyOutgoing;
            copy.replySender = replySender;
            copy.replyPreview = replyPreview;
            copy.textRecipient = textRecipient;
            return copy;
        }
    }

    public interface Listener {
        void peersChanged();
        void message(Peer peer, Message message, boolean update);
        default boolean commitOutgoing(Peer peer, Message message) throws IOException { return false; }
        void error(String text);
        default void networkStateChanged(boolean available, String reason) { }
        default void networkReset() { }
        default void offerCanceled(Peer peer, long packet) { throw new IllegalStateException("附件取消处理尚未就绪"); }
        default void offerFileCanceled(Peer peer, long packet, int fileId) { throw new IllegalStateException("附件取消处理尚未就绪"); }
        default void fileProgress(Peer peer, long packet, long file, int percent, String state) { }
        default void fileProgress(
                Peer peer, long packet, long file, int percent, String state, double bytesPerSecond) {
            fileProgress(peer, packet, file, percent, state);
        }
    }

    public interface SocketBinding {
        default void send(DatagramSocket socket, byte[] bytes, InetSocketAddress destination)
                throws IOException {
            socket.send(new DatagramPacket(bytes, bytes.length, destination));
        }
        void bind(DatagramSocket socket) throws IOException;
        void bind(Socket socket) throws IOException;
        default void bind(Socket socket, InetAddress destination) throws IOException { bind(socket); }
        default boolean shouldRetryWithoutSourceBind(InetAddress destination) throws IOException { return false; }
        default void bindAccepted(Socket socket) throws IOException { }
        default boolean allows(InetAddress address) throws IOException { return true; }
        default boolean isLocalAddress(InetAddress address) throws IOException { return false; }
        default Collection<InetAddress> broadcasts() throws IOException { return null; }
        // null 表示没有实体局域网；键只包含路由身份和 IPv4，不包含互联网验证状态。
        default Object networkKey() throws IOException { return this; }
        default String description() throws IOException { return "物理局域网"; }
        default void changed() { }
    }

    public interface Progress {
        void update(int percent);
        default void update(int percent, double bytesPerSecond) { update(percent); }
        default void stage(String value) { }
    }

    public static final class OfferRevokedException extends IOException {
        private static final long serialVersionUID = 1L;
        public OfferRevokedException() { super("对方已取消发送"); }
    }

    public static final class TransportUnavailableException extends IOException {
        private static final long serialVersionUID = 1L;
        public TransportUnavailableException(String message) { super(message); }
        public TransportUnavailableException(IOException cause) { super(cause.getMessage(), cause); }
    }

    public static final class SourceChangedException extends IOException {
        private static final long serialVersionUID = 1L;
        public final int[] fileIds;

        public SourceChangedException(String message, int[] fileIds) {
            super(message);
            this.fileIds = fileIds == null ? new int[0] : fileIds.clone();
        }
    }

    public static final class Transfer implements AutoCloseable {
        private volatile boolean cancelled, paused;
        private volatile Socket socket;
        private Closeable preparingInput;
        public Progress preparation;
        public boolean retryOnStall;
        FileConnection parkedBatch;
        ConnectCancellation connecting;
        boolean requireTrust;
        Integer expectedEpoch;

        public void expectTransport(int epoch) { expectedEpoch = epoch; }

        public void requireTrustedPeer() { requireTrust = true; }
        public boolean isCancelled() { return cancelled; }
        public boolean isPaused() { return paused; }
        public synchronized void pause() {
            paused = true;
            close();
        }
        synchronized void attach(Socket value) throws IOException {
            if (cancelled) {
                value.close();
                throw new IOException("已取消传输");
            }
            socket = value;
        }
        synchronized void detach(Socket value) {
            if (socket == value) socket = null;
        }
        public synchronized void attachInput(Closeable input) throws IOException {
            if (cancelled) {
                input.close();
                throw new IOException("已取消传输");
            }
            preparingInput = input;
        }
        public synchronized void detachInput(Closeable input) {
            if (preparingInput == input) preparingInput = null;
        }
        @Override
        public synchronized void close() {
            cancelled = true;
            if (connecting != null) connecting.close();
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) { }
            }
            if (preparingInput != null) {
                try {
                    preparingInput.close();
                } catch (IOException ignored) { }
            }
        }
    }

    static final class Pending {
        final Peer peer;
        final InetSocketAddress endpoint;
        final String login, deviceId, fingerprint;
        final AtomicBoolean sending = new AtomicBoolean();
        final AtomicBoolean transmitting = new AtomicBoolean();
        volatile boolean delivered, directFailed, canceled;
        boolean requireTrust, localDeferred;
        volatile long attemptStarted = System.nanoTime();
        volatile Socket connectingSocket;
        Message message;
        byte[] bytes;
        long last;
        int attempts;

        Pending(Peer peer) {
            this.peer = peer;
            endpoint = peer.endpoint;
            login = peer.login;
            deviceId = peer.deviceId;
            fingerprint = peer.fingerprint;
        }
    }

    static final class Offer {
        File file;
        long size, modified, expires, packet, id, progressVersion;
        long pausePendingForVersion;
        Source source;
        Peer peer;
        Message message;
        int percent;
        String state, deviceId, fingerprint, sha256, storedMessageState, storedOrigin;
        boolean canceled, stored, sourceMissing, verifiedSource;
        final Set<Socket> activeSockets = new HashSet<>();
        final Map<Socket, Long> activeStreams = new HashMap<>();
        final AtomicBoolean pushing = new AtomicBoolean();
    }

    static final class PendingDownload {
        boolean requireTrust;
        final String deviceId, fingerprint;
        final long packet, fileId, offset;
        final long createdAt = System.nanoTime();
        volatile boolean directFailed;
        volatile Socket directSocket, pushedClient;
        volatile SSLSocket pushedSocket;
        final AtomicBoolean claimed = new AtomicBoolean();
        final CountDownLatch ready = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);

        PendingDownload(String deviceId, String fingerprint, long packet, long fileId, long offset) {
            this.deviceId = deviceId;
            this.fingerprint = fingerprint;
            this.packet = packet;
            this.fileId = fileId;
            this.offset = offset;
        }
    }

    static final class FileConnection {
        Socket raw;
        SSLSocket tls;
        String deviceId, fingerprint;
        InetSocketAddress endpoint;
        int epoch, files;
        long idleSince;
        ScheduledFuture<?> idleTimeout;
        Transfer parkedBy;
    }

    static final class ReverseRequest {
        boolean atCapacity;
        String deviceId, fingerprint;
        int port;
        Socket client, direct;
        ConnectionClass kind;
        final CountDownLatch ready = new CountDownLatch(1);
    }

    public static final class ConnectCancellation implements AutoCloseable {
        private volatile boolean cancelled;
        private Runnable callback;
        public boolean isCancelled() { return cancelled; }
        void onCancel(Runnable action) {
            boolean run;
            synchronized (this) {
                run = cancelled;
                if (!run) callback = action;
            }
            if (run) action.run();
        }
        synchronized void detach() {
            callback = null;
        }
        @Override
        public void close() {
            Runnable action;
            synchronized (this) {
                if (cancelled) return;
                cancelled = true;
                action = callback;
                callback = null;
            }
            if (action != null) action.run();
        }
    }

    enum ConnectionClass { CONTROL, DATA, TOOL }

    static final class ConnectionCapacityException extends IOException {
        private static final long serialVersionUID = 1L;
        ConnectionCapacityException() { super("连接额度暂满，请稍后重试"); }
    }

    interface PeerConnector {
        void connect(Socket socket, InetSocketAddress target) throws IOException;
    }

    public interface Source {
        String key();
        String name();
        long size();
        long modified();
        InputStream open(long offset) throws IOException;
        default boolean verifiedUnchanged() throws IOException { return false; }
        default String relativePath() { return null; }
    }

    public interface SourceResolver {
        Source resolve(String key) throws IOException;
    }

    volatile SocketBinding socketBinding;
    public volatile boolean allowClipboardPush;
    public volatile Predicate<Peer> clipboardSyncAllowed = peer -> false;
    public volatile LanClipboard.Receiver clipboardReceiver;
    // 静默 6 秒后逐个单播 ENTRY，连续 3 次无回应判离线；网络切换或手动刷新后 2 次无回应即离线。
    long heartbeatIdle = TimeUnit.SECONDS.toNanos(6);
    long heartbeatRetry = TimeUnit.SECONDS.toNanos(3);
    int idleMisses = 3;
    int verifyMisses = 2;

    final Object gate = new Object();
    final Map<String, Peer> peers = new LinkedHashMap<>();
    final Map<Long, Pending> pending = new HashMap<>();
    int outgoingActive;
    final Map<String, Integer> outgoingPeers = new HashMap<>();
    final Map<String, Offer> offers = new HashMap<>();
    final List<PendingDownload> pendingDownloads = new ArrayList<>();
    final List<FileConnection> idleFileConnections = new ArrayList<>();
    volatile int concurrentReceiveLimit = 3;
    public void setDownloadLimitKiB(int value) { fileTransfer.downloadLimitKiB = TransferRate.normalizedLimit(value); }
    LongConsumer verificationRead;
    ToLongFunction<File> receiveAvailableSpace = LanFileTransfer::availableSpace;
    final Map<File, Long> receiveReservations = new HashMap<>();
    final Map<Socket, String> fileBatchPeers = new HashMap<>();
    final Set<String> activeSyncPeers = new HashSet<>();
    final Set<String> queuedIdleSync = new HashSet<>();
    final ExecutorService idleSyncWorkers = Executors.newFixedThreadPool(2, runnable -> {
        Thread worker = new Thread(runnable, "feiq-idle-sync");
        worker.setDaemon(true);
        return worker;
    });
    final ExecutorService urgentSyncWorkers = Executors.newFixedThreadPool(4, runnable -> {
        Thread worker = new Thread(runnable, "feiq-urgent-sync");
        worker.setDaemon(true);
        return worker;
    });
    final Map<String, ReverseRequest> reverseRequests = new HashMap<>();
    final Set<String> activeReverseRequests = new HashSet<>();
    int transportEpoch;
    PeerConnector peerConnector = (socket, target) -> socket.connect(target, 8000);
    PeerConnector discoveryConnector = (socket, target) -> socket.connect(target, 1200);
    // 停止网络不能等待 gate 内尚未返回的系统绑定，连接集合支持独立关闭。
    final Set<Socket> connections = ConcurrentHashMap.newKeySet();
    final Map<Socket, ConnectionClass> connectionClasses = new HashMap<>();
    final Set<Socket> outboundControls = new HashSet<>();
    int controlActive, dataActive, toolActive;
    final Map<Socket, String> connectionFingerprints = new ConcurrentHashMap<>();
    final Set<Socket> probeSockets = ConcurrentHashMap.newKeySet();
    private final Consumer<String> transportRevoked = pool::transportRevoked;
    final AtomicLong sequence = new AtomicLong(new SecureRandom().nextInt(0x3fffffff));
    final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService fileWorkers = Executors.newFixedThreadPool(24);
    final ExecutorService controlWorkers = Executors.newFixedThreadPool(16);
    final ExecutorService messageWorkers = Executors.newFixedThreadPool(6);
    final ExecutorService probeWorkers = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "feiq-probe");
        thread.setDaemon(true);
        return thread;
    });
    final Listener listener;
    final boolean loopback;
    final int port;
    final String login, host;
    String deviceId;
    SecureIdentity security;
    SourceResolver sourceResolver;
    File dataRoot;
    int unflushedOfferCompletions;
    ScheduledFuture<?> offerFlush;
    volatile int pendingFileLimit = 10000;
    boolean offersPersistingClosed, completionJournalCleanupPending, deliveryDirty;
    volatile String avatar = "default";
    public volatile String nickname, group;
    volatile DatagramSocket udp;
    Object networkKey;
    volatile ServerSocket tcp;
    volatile boolean closed, started, networkAvailable;
    private boolean cleanupStarted;
    final Map<String, PendingRelease> pendingReleases = new LinkedHashMap<>();
    static final Set<String> receivingPaths = new HashSet<>();
    static final Set<File> activePartials = new HashSet<>();

    public LanNode(
            int port, boolean loopback, String login, String host,
            String nickname, String group, Listener listener) {
        if (port < 1024 || port > 65535) throw new IllegalArgumentException("端口须为 1024–65535");
        this.port = port;
        this.loopback = loopback;
        this.login = Protocol.field(login);
        this.host = Protocol.field(host);
        this.nickname = nickname;
        this.group = group;
        this.listener = listener;
    }

    public void setSocketBinding(SocketBinding binding) {
        if (started) throw new IllegalStateException("需在启动前设置网络");
        socketBinding = binding;
    }
    public void setConcurrentReceiveLimit(int value) { concurrentReceiveLimit = value >= 1 && value <= 6 ? value : 3; }
    public void setSourceResolver(SourceResolver resolver) {
        if (started) throw new IllegalStateException("需在启动前设置文件来源");
        sourceResolver = resolver;
    }
    public void setPendingFileLimit(int value) {
        pendingFileLimit = value >= MIN_FILE_LIMIT && value <= MAX_FILE_LIMIT ? value : 10000;
    }
    public void setAvatar(String value) {
        String normalized = Protocol.normalizeAvatar(value);
        if (normalized == null) throw new IllegalArgumentException("头像数据无效");
        avatar = normalized;
    }
    public void setDeviceId(String value) {
        if (started) throw new IllegalStateException("需在启动前设置身份");
        deviceId = Protocol.normalizeDeviceId(value);
    }
    public SecureIdentity security() { return security; }
    public void configureSecurity(File root, SecureIdentity.Confirmation confirmation) throws IOException {
        configureSecurity(root, new SecureIdentity(root), confirmation);
    }
    public void configureSecurity(
            File root, SecureIdentity identity, SecureIdentity.Confirmation confirmation) throws IOException {
        if (started) throw new IllegalStateException("安全身份必须在启动前配置");
        dataRoot = root;
        security = identity;
        security.confirmation = confirmation;
        security.observeRevocation(transportRevoked);
        synchronized (StoredOffers.writer) {
            offerStore.restoreOffers();
        }
    }
    public String forgetSecurity(Peer peer) throws IOException { return security.forget(peer.deviceId); }
    public void rememberPeers(Collection<Peer> saved) {
        synchronized (gate) {
            for (Peer peer : saved) {
                if (peers.size() < 1000 && (!loopback || peer.endpoint.getAddress().isLoopbackAddress())) {
                    peer.conversationId = peer.id();
                    peers.put(peer.id(), peer);
                }
            }
        }
    }
    public void rememberEndpoints(Collection<InetSocketAddress> endpoints) { discovery.rememberEndpoints(endpoints); }
    public boolean networkAvailable() { return !closed && networkAvailable; }
    public String networkStatus() { return discovery.networkStatus(); }
    public String networkDescription() {
        try {
            if (loopback) return "回环测试";
            return socketBinding == null ? "未选择物理网络" : socketBinding.description();
        } catch (IOException error) {
            return error.getMessage();
        }
    }
    public int port() { return port; }
    public int transportEpoch() {
        synchronized (gate) {
            return transportEpoch;
        }
    }
    public boolean refreshSendTarget(Peer target, int epoch) {
        synchronized (gate) {
            if (closed || !networkAvailable || udp == null || epoch != transportEpoch) return false;
            for (Peer peer : peers.values()) {
                if (peer.online && target.deviceId.equals(peer.deviceId) && target.fingerprint.equals(peer.fingerprint)) {
                    target.endpoint = peer.endpoint;
                    target.login = peer.login;
                    return true;
                }
            }
            return false;
        }
    }

    public List<Peer> peers() {
        synchronized (gate) {
            return new ArrayList<>(peers.values());
        }
    }
    public void start() throws IOException {
        if (closed || started) throw new IOException("服务已启动或关闭");
        started = true;
        try {
            refresh();
            timer.scheduleWithFixedDelay(discovery::tick, 1, 1, TimeUnit.SECONDS);
        } catch (IOException | RuntimeException error) {
            close();
            throw error;
        }
    }

    public void networkChanged() { discovery.networkChanged(); }
    /** 网络切换、用户刷新或回到前台时立即复核：仍能回应的联系人保持在线，失联者约 6 秒内离线，离线联系人立即探测恢复。 */
    public void revalidate() { discovery.revalidate(); }
    public void refresh() throws IOException { discovery.refresh(); }
    public void probe(InetSocketAddress to) throws IOException { discovery.probe(to, false, true); }
    static void closeSocket(Socket socket) {
        // 建连失败、取消或额度不足时还未取得连接，收尾不能覆盖原始失败原因。
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) { }
    }
    public static InetSocketAddress endpoint(String text) throws IOException { return LanDiscovery.endpoint(text); }

    byte[] encode(int command, String body, String extra) {
        int mode = command & 255;
        String avatarData = mode == Protocol.ENTRY || mode == Protocol.ANSWER || mode == Protocol.ABSENCE
                ? avatar : null;
        return Protocol.encode(
                sequence.incrementAndGet(), login, host, command | Protocol.UTF8,
                body, extra, deviceId, avatarData, security == null ? null : security.fingerprint);
    }

    private void networkState(boolean available, String reason) { discovery.networkState(available, reason); }
    private void switchNetwork(Object key) throws IOException { discovery.switchNetwork(key); }
    void send(byte[] bytes, InetSocketAddress to) throws IOException { discovery.send(bytes, to); }
    boolean routeAllowed(InetAddress address) { return discovery.routeAllowed(address); }
    void handle(Protocol.Packet packet, InetSocketAddress from) throws IOException {
        handle(packet, packet.replyPort > 0 ? new InetSocketAddress(from.getAddress(), packet.replyPort) : from, false);
    }
    void handle(Protocol.Packet p, InetSocketAddress from, boolean secure) throws IOException {
        discovery.handle(p, from, secure, transportEpoch());
    }
    private void probeTcp(InetSocketAddress target) { discovery.probeTcp(target, transportEpoch()); }
    static boolean idleSyncDue(Peer peer, long now) { return LanSecureSession.idleSyncDue(peer, now); }
    private void syncPeer(Peer peer) { sessions.syncPeer(peer, transportEpoch()); }
    private void tick() { discovery.tick(); }

    boolean registerConnection(Socket s, ConnectionClass k, boolean out) { return pool.registerConnection(s, k, out); }
    boolean moveConnection(Socket s, ConnectionClass k) { return pool.moveConnection(s, k); }
    public void releaseConnection(Socket socket) { pool.releaseConnection(socket); }
    Socket connectSocket(
            Socket s, InetSocketAddress target, Set<Socket> reg,
            Consumer<Socket> before, PeerConnector connector) throws IOException {
        return pool.connectSocket(s, target, reg, before, connector);
    }
    Socket secureConnect(InetSocketAddress endpoint) throws IOException {
        return pool.secureConnect(endpoint, null, ConnectionClass.CONTROL);
    }
    Socket secureConnect(InetSocketAddress endpoint, Consumer<Socket> before) throws IOException {
        return pool.secureConnect(endpoint, before, ConnectionClass.CONTROL);
    }
    Socket secureConnect(InetSocketAddress endpoint, Consumer<Socket> before, ConnectionClass kind)
            throws IOException {
        return pool.secureConnect(endpoint, before, kind);
    }
    /** 回连只改变 TCP 建连方向，TLS 配对与共享、远控权限仍走原有检查。 */
    public Socket connectPeer(Peer peer, int targetPort) throws IOException {
        return pool.connectPeer(peer, targetPort, new ConnectCancellation(), false);
    }
    public Socket connectPeer(Peer peer, int targetPort, ConnectCancellation cancel) throws IOException {
        return pool.connectPeer(peer, targetPort, cancel, false);
    }
    Socket connectPeer(Peer peer, int targetPort, ConnectCancellation cancel, boolean control) throws IOException {
        return pool.connectPeer(peer, targetPort, cancel, control);
    }
    void serveReverse(
            InetSocketAddress endpoint, int servicePort, String ticket,
            String id, String fingerprint, int epoch) {
        pool.serveReverse(endpoint, servicePort, ticket, id, fingerprint, epoch);
    }

    public static boolean isUnconfirmedState(String state) { return LanOfferStore.isUnconfirmedState(state); }
    static int storedTimeoutMilliseconds(long size) { return LanFileTransfer.storedTimeoutMilliseconds(size); }
    public boolean hasActiveOutgoingTransfer(String peerId, long packet) { return offerStore.hasActiveOutgoingTransfer(peerId, packet); }
    public boolean hasActiveOutgoingTransfer(String peerId) { return offerStore.hasActiveOutgoingTransfer(peerId); }
    public boolean canCancelOutgoing(String peerId, long packet) { return offerStore.canCancelOutgoing(peerId, packet); }
    public boolean hasPendingText(String id) {
        synchronized (gate) {
            return pending.values().stream().anyMatch(item -> id.equals(item.peer.id()) && item.message.files.isEmpty());
        }
    }
    public void stopQueuedTexts(String peer) {
        List<Pending> stopped = new ArrayList<>();
        synchronized (gate) {
            for (Pending item : pending.values()) {
                if (item.message.textRecipient != null && (peer == null || peer.equals(item.peer.id()))) {
                    item.canceled = true;
                    stopped.add(item);
                }
            }
            for (Pending item : stopped) pending.remove(item.message.number);
        }
        for (Pending item : stopped) closeSocket(item.connectingSocket);
    }
    public boolean canCancelOutgoingFile(String peerId, long packet, int fileId) {
        return offerStore.canCancelOutgoingFile(peerId, packet, fileId);
    }
    public boolean hasActiveOutgoingFile(String peerId, long packet, int fileId) {
        return offerStore.hasActiveOutgoingFile(peerId, packet, fileId);
    }
    public boolean commitIdleFileDeletion(String peerId, long packet, int fileId, String state,
            boolean pendingOffer, java.util.function.BooleanSupplier commit) throws IOException {
        return StoredOffers.commitIdleFileDeletion(this, peerId, packet, fileId, state, pendingOffer, commit);
    }
    public boolean cancelOutgoingFile(String peerId, long packet, int fileId, String state, boolean notify) throws IOException {
        return offerStore.cancelOutgoingFile(peerId, packet, fileId, state, notify);
    }
    public boolean hasUndeliveredOutgoing(String peerId, long packet, String state) {
        return offerStore.hasUndeliveredOutgoing(peerId, packet, state);
    }
    public boolean cancelOutgoing(String peerId, long packet) throws IOException { return offerStore.cancelOutgoing(peerId, packet); }
    public boolean cancelOutgoing(String peerId, long packet, String state, boolean notify) throws IOException {
        return offerStore.cancelOutgoing(peerId, packet, state, notify);
    }
    /** 在邀请写锁内提交历史，返回改变的文件编号集合。返回 null 表示历史已失效，保留原授权。 */
    public boolean commitStoppedRetry(String peerId, long packet,
                                      Function<Map<Integer, String>, Set<Integer>> commit) throws IOException {
        return offerStore.cancelOutgoingInternal(peerId, packet, null, true, false, commit);
    }
    public boolean cancelUndeliveredOutgoing(String peerId, long packet, String state, boolean notify) throws IOException {
        return offerStore.cancelUndeliveredOutgoing(peerId, packet, state, notify);
    }
    public void cancelUndeliveredOutgoingForPeer(String peerId) throws IOException { offerStore.cancelUndeliveredOutgoingForPeer(peerId); }
    public void cancelUndeliveredOutgoingForPeer(String peerId, Collection<Long> packets) throws IOException {
        offerStore.cancelUndeliveredOutgoingForPeer(peerId, packets);
    }
    public void awaitSendSlot(Transfer task) throws IOException { offerStore.awaitSendSlot(task); }
    public void checkOfferCapacity(int count) throws IOException { offerStore.checkOfferCapacity(count); }
    public static void cancelStoredOffers(File root, String peerId, Collection<Long> packets) throws IOException {
        StoredOffers.cancel(root, peerId, packets, true);
    }
    public static void cancelStoredOffers(File root, String peerId, long packet) throws IOException {
        StoredOffers.cancel(root, peerId, Collections.singleton(packet), false);
    }
    public static void cancelStoredOffer(File root, String peerId, long packet, int fileId) throws IOException {
        StoredOffers.cancel(root, peerId, Collections.singleton(packet), false, fileId);
    }
    public void restoreOutgoingStates(Map<String, String> states) throws IOException { offerStore.restoreOutgoingStates(states); }
    public void replayCompletedOutgoingStates() { offerStore.replayCompletedOutgoingStates(); }
    public Message sendMessage(Peer peer, String text, List<File> paths) throws IOException {
        return offerStore.sendMessage(peer, text, paths, null);
    }
    public Message sendReply(Peer peer, String text, List<File> paths, Message ref, Transfer task) throws IOException {
        return offerStore.sendMessage(peer, text, paths, null, Collections.emptyMap(), task, ref);
    }
    public Message sendFiles(Peer peer, List<File> paths, Map<String, String> rel) throws IOException {
        return offerStore.sendFiles(peer, paths, rel);
    }
    public Message sendFiles(Peer peer, List<File> paths, Map<String, String> rel, Transfer task) throws IOException {
        return offerStore.sendMessage(peer, "", paths, null, rel, task);
    }
    public Message sendFiles(Peer peer, List<File> paths, Map<String, String> rel, Transfer task, Message reply) throws IOException {
        return offerStore.sendMessage(peer, "", paths, null, rel, task, reply);
    }
    public Message sendSources(Peer peer, List<Source> sources) throws IOException { return offerStore.sendSources(peer, sources); }
    public Message sendSources(Peer peer, List<Source> sources, Transfer task) throws IOException {
        return offerStore.sendSources(peer, sources, task);
    }
    public Message sendSources(Peer peer, List<Source> sources, Transfer task, Message reply) throws IOException {
        return offerStore.sendSources(peer, sources, task, reply);
    }
    public Message retryMessage(Peer peer, Message original) throws IOException {
        return retryMessage(peer, original, transportEpoch(), false);
    }
    public boolean isPeerTrusted(Peer peer) { return security != null && security.isTrusted(peer.deviceId, peer.fingerprint); }
    public int pendingMessageCount() {
        synchronized (gate) {
            return pending.size();
        }
    }
    public Message retryMessage(Peer peer, Message original, int epoch, boolean requireTrust) throws IOException {
        return offerStore.retryMessage(peer, original, epoch, requireTrust);
    }
    public Message retryMessage(Peer peer, Message original, int epoch, boolean requireTrust, BooleanSupplier valid) throws IOException {
        return offerStore.retryMessage(peer, original, epoch, requireTrust, valid);
    }
    public void requireSecurePeer(Peer peer) throws IOException { sessions.requireSecurePeer(peer); }
    public void verifyPeer(Peer peer) throws IOException { sessions.verifyPeer(peer); }
    public void verifyPeer(Peer peer, Transfer transfer) throws IOException { sessions.verifyPeer(peer, transfer); }
    private Peer releaseTarget(PendingRelease item, boolean allowHint) { return releaseQueue.releaseTarget(item, allowHint); }
    private void queueRelease(Peer peer, String body) { releaseQueue.queueRelease(peer, body); }
    private void retryReleases() { releaseQueue.retryReleases(); }
    public void notifyReceivePaused(Peer peer, long packet, int fileId) {
        if (packet > 0 && fileId >= 0) releaseQueue.queueRelease(peer, "pause:" + packet + ":" + fileId);
    }
    public void cancelPendingPause(Peer peer, long packet, Integer fileId) {
        if (fileId == null) releaseQueue.cancelBatchPauses(peer.deviceId, peer.fingerprint, packet);
        else releaseQueue.cancelPendingPause(peer.deviceId, peer.fingerprint, packet, fileId);
    }
    public void reject(Peer peer, long packet) throws IOException { reject(peer, packet, null); }
    public void reject(Peer peer, long packet, Integer fileId) throws IOException {
        reject(peer, packet, fileId, null);
    }
    public void reject(Peer peer, long packet, Integer fileId, Runnable confirmed) throws IOException {
        if (fileId != null && fileId < 0) throw new IllegalArgumentException("附件编号无效");
        cancelPendingPause(peer, packet, fileId);
        requireSecurePeer(peer);
        String body = fileId == null ? Long.toString(packet) : "reject:" + packet + ":" + fileId;
        releaseQueue.queueRelease(peer, body, confirmed);
    }
    public boolean offering(String peer, long packet, long file) { return offerStore.offering(peer, packet, file); }
    public void revokeOffers() throws IOException { offerStore.revokeOffers(); }
    public boolean isOffered(File file) { return offerStore.isOffered(file); }
    /** 接收服务在 SAF 导出阶段取消时，网络步骤虽已完成，当前批量连接仍须立即丢弃。 */
    public void discardFileBatch(Peer peer) { fileTransfer.discardFileBatch(peer); }
    public void discardFileBatch(Transfer task) { fileTransfer.discardFileBatch(task); }
    public static void cleanExpiredPartial(File part, long cutoff) throws IOException { LanFileTransfer.cleanExpiredPartial(part, cutoff); }
    public static void discardPartial(Peer peer, long packet, Protocol.Attachment file, File dest) throws IOException {
        LanFileTransfer.discardPartial(peer, packet, file, dest);
    }
    public void receiveFile(
            Peer peer, long packet, Protocol.Attachment file, File dest, Transfer transfer, Progress progress) throws IOException {
        fileTransfer.receiveFile(peer, packet, file, dest, transfer, progress);
    }
    public static File partialFile(Peer peer, long packet, Protocol.Attachment file, File dest) {
        return LanFileTransfer.partialFile(peer, packet, file, dest);
    }
    public static long partialLength(Peer peer, long packet, Protocol.Attachment file, File dest) throws IOException {
        return LanFileTransfer.partialLength(peer, packet, file, dest);
    }
    public static long availableSpace(File directory) { return LanFileTransfer.availableSpace(directory); }
    public static void requireSpace(File directory, long extra) throws IOException { LanFileTransfer.requireSpace(directory, extra); }

    /** 先终止网络与未确认配对，数据库及任务清理仍可在后台队列完成。 */
    public void stopListening() {
        if (!pool.stopListening()) return;
        try {
            timer.execute(offerStore::flushOfferCompletions);
        } catch (RejectedExecutionException ignored) {
            // close() 仍会同步保存确认日志。
        }
    }

    @Override
    public void close() {
        synchronized (StoredOffers.writer) {
            if (cleanupStarted) return;
            cleanupStarted = true;
            offerStore.flushOfferCompletions();
            synchronized (gate) {
                // 最后保存失败也保留原快照和日志；清空内存后禁止连接 finally 再次写盘。
                offersPersistingClosed = true;
                if (!closed) {
                    for (Peer peer : peers.values()) {
                        try {
                            send(encode(Protocol.EXIT, nickname, null), peer.endpoint);
                        } catch (IOException ignored) { }
                    }
                }
                stopListening();
                pool.releaseAllLocked();
                offers.clear();
                releaseQueue.removeReleases(item -> true);
                for (Pending item : pending.values()) {
                    SendRetry.RETRYABLE.set(item.message, "已断开，未确认送达");
                    listener.message(item.peer, item.message.copy(), true);
                }
                pending.clear();
            }
        }
        timer.shutdownNow();
        fileWorkers.shutdownNow();
        controlWorkers.shutdownNow();
        messageWorkers.shutdownNow();
        probeWorkers.shutdownNow();
        discovery.shutdown();
        idleSyncWorkers.shutdownNow();
        urgentSyncWorkers.shutdownNow();
        if (security != null) security.removeRevocationObserver(transportRevoked);
    }
}
