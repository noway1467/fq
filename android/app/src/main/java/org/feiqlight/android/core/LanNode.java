package org.feiqlight.android.core;

import org.feiqlight.android.core.StoredOffers.StoredOfferState;
import java.io.*;
import java.net.*;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLSocket;

/** 无 Android 依赖的通信核心，JVM 测试直接运行 APK 使用的同一份代码。 */
public final class LanNode implements AutoCloseable {
    final LanReleaseQueue releaseQueue=new LanReleaseQueue(this);
    final LanOfferStore offerStore=new LanOfferStore(this);
    final LanFileTransfer fileTransfer=new LanFileTransfer(this);
    final LanSecureSession sessions=new LanSecureSession(this);

    // 不设产品级单文件上限，长度仍受协议和文件系统能力约束。
    public static final long MAX_FILE=Long.MAX_VALUE;
    public static final class Peer {
        public volatile InetSocketAddress endpoint;
        public volatile String login, host, deviceId, conversationId;
        public volatile String fingerprint;
        public volatile String name, group, avatar;
        String avatarDigest;
        public volatile boolean utf8, online;
        public volatile long lastSeen;
        // 仅供在线复核：最近一次单播探测及之后连续未回应次数；初值取创建时刻，nanoTime 原点为负也不会误判。
        volatile long probed=System.nanoTime();
        Long nextSync;
        volatile int misses;
        public Peer(InetSocketAddress endpoint,String login,String host,String name,String group) {
            this.endpoint=endpoint; this.login=login; this.host=host; this.name=name; this.group=group;
        }
        public String id() { return conversationId!=null ? conversationId : deviceId!=null ? "device:"+deviceId : endpoint.getAddress().getHostAddress()+":"+endpoint.getPort()+"/"+login; }
    }
    public static final class Message {
        public long number, time;
        public String text, state;
        public boolean outgoing;
        public long replyPacket;
        public boolean replyOutgoing;
        public String replySender,replyPreview;
        public List<Protocol.Attachment> files=new ArrayList<>();
        // 仅本机发送流程填写，绝不编码进网络报文。
        public List<String> localPaths=new ArrayList<>();
        public Set<Integer> canceledFileIds=new HashSet<>();
        public Message copy() {
            Message m=new Message(); m.number=number; m.time=time; m.text=text; m.state=state; m.outgoing=outgoing; m.files=new ArrayList<>(files); m.localPaths=new ArrayList<>(localPaths);m.canceledFileIds=new HashSet<>(canceledFileIds);m.replyPacket=replyPacket;m.replyOutgoing=replyOutgoing;m.replySender=replySender;m.replyPreview=replyPreview;return m;
        }
    }
    public interface Listener {
        void peersChanged();
        void message(Peer peer, Message message, boolean update);
        void error(String text);
        default void networkStateChanged(boolean available,String reason) { }
        default void networkReset() { }
        default void offerCanceled(Peer peer,long packet) { }
        default void offerFileCanceled(Peer peer,long packet,int fileId) { }
        default void fileProgress(Peer peer,long packet,long file,int percent,String state) { }
        default void fileProgress(Peer peer,long packet,long file,int percent,String state,double bytesPerSecond) { fileProgress(peer,packet,file,percent,state); }
    }
    public interface SocketBinding {
        default void send(DatagramSocket socket,byte[] bytes,InetSocketAddress destination)throws IOException {socket.send(new DatagramPacket(bytes,bytes.length,destination));}
        void bind(DatagramSocket socket) throws IOException;
        void bind(Socket socket) throws IOException;
        default void bind(Socket socket,InetAddress destination) throws IOException { bind(socket); }
        default boolean shouldRetryWithoutSourceBind(InetAddress destination) throws IOException { return false; }
        default void bindAccepted(Socket socket) throws IOException { }
        default boolean allows(InetAddress address) throws IOException { return true; }
        default Collection<InetAddress> broadcasts() throws IOException { return null; }
        // null 表示没有实体局域网；键只包含路由身份和 IPv4，不包含互联网验证状态。
        default Object networkKey() throws IOException { return this; }
        default String description() throws IOException {return "物理局域网";}
        default void changed() { }
    }
    volatile SocketBinding socketBinding;
    public volatile boolean allowClipboardPush;
    public volatile java.util.function.Predicate<Peer> clipboardSyncAllowed=peer->false;
    public volatile LanClipboard.Receiver clipboardReceiver;
    public void setSocketBinding(SocketBinding binding) { if(started) throw new IllegalStateException("需在启动前设置网络"); socketBinding=binding; }
    private final AtomicBoolean networkDirty=new AtomicBoolean();
    private volatile long fastRefreshUntil;
    public void networkChanged() {
        if(closed)return;
        SocketBinding binding=socketBinding;if(binding!=null)binding.changed();
        fastRefreshUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        if(networkDirty.compareAndSet(false,true))try {timer.execute(this::tick);}catch(RejectedExecutionException ignored) { }
    }
    // 静默 6 秒后逐个单播 ENTRY，连续 3 次无回应判离线；网络切换或手动刷新后 2 次无回应即离线。
    long heartbeatIdle=TimeUnit.SECONDS.toNanos(6), heartbeatRetry=TimeUnit.SECONDS.toNanos(3);
    int idleMisses=3, verifyMisses=2;
    private volatile long verifyFrom=System.nanoTime();
    /** 网络切换、用户刷新或回到前台时立即复核：仍能回应的联系人保持在线，失联者约 6 秒内离线，离线联系人立即探测恢复。 */
    public void revalidate() {
        long now=System.nanoTime();verifyFrom=now;
        synchronized(gate){
            for(Peer peer:peers.values()){
                if(!peer.online)peer.misses=0;
                if(peer.misses==0)peer.probed=now-heartbeatRetry;
            }
        }
        if(networkDirty.compareAndSet(false,true))try {timer.execute(this::tick);}catch(RejectedExecutionException ignored) { }
    }
    public interface Progress { void update(int percent); default void update(int percent,double bytesPerSecond) { update(percent); } default void stage(String value) { } }
    public static final class OfferRevokedException extends IOException {
        private static final long serialVersionUID=1L;
        public OfferRevokedException() { super("对方已取消发送"); }
    }
    public static final class Transfer implements AutoCloseable {
        private volatile boolean cancelled;
        private volatile boolean paused;
        private volatile Socket socket;
        private Closeable preparingInput;
        public Progress preparation;
        FileConnection parkedBatch;
        ConnectCancellation connecting;
        boolean requireTrust;
        public void requireTrustedPeer(){requireTrust=true;}
        public boolean isCancelled() { return cancelled; }
        public boolean isPaused() { return paused; }
        public synchronized void pause() { paused=true;close(); }
        synchronized void attach(Socket value) throws IOException {
            if (cancelled) { value.close(); throw new IOException("已取消传输"); } socket=value;
        }
        synchronized void detach(Socket value) {if(socket==value)socket=null;}
        public synchronized void attachInput(Closeable input)throws IOException {if(cancelled){input.close();throw new IOException("已取消传输");}preparingInput=input;}
        public synchronized void detachInput(Closeable input){if(preparingInput==input)preparingInput=null;}
        @Override public synchronized void close() { cancelled=true;if(connecting!=null)connecting.close(); if (socket!=null) try { socket.close(); } catch (IOException ignored) { } if(preparingInput!=null)try{preparingInput.close();}catch(IOException ignored){} }
    }
    static final class Pending {
        final Peer peer;
        final InetSocketAddress endpoint;
        final String login,deviceId,fingerprint;
        final AtomicBoolean sending=new AtomicBoolean();
        final AtomicBoolean transmitting=new AtomicBoolean();
        volatile boolean delivered,directFailed,canceled;
        boolean requireTrust,localDeferred;
        volatile long attemptStarted=System.nanoTime();
        volatile Socket connectingSocket;
        Message message; byte[] bytes; long last; int attempts;
        Pending(Peer peer){this.peer=peer;endpoint=peer.endpoint;login=peer.login;deviceId=peer.deviceId;fingerprint=peer.fingerprint;}
    }
    static final class Offer {
        File file; long size, modified, expires;
        Source source;
        Peer peer; Message message; long packet, id, progressVersion; int percent; String state;
        String deviceId,fingerprint,sha256,storedMessageState,storedOrigin;
        boolean canceled,stored,sourceMissing,verifiedSource;
        final Set<Socket> activeSockets=new HashSet<>();
        final Map<Socket,Long> activeStreams=new HashMap<>();
        final AtomicBoolean pushing=new AtomicBoolean();
    }
    static final class PendingDownload {
        boolean requireTrust;
        final String deviceId,fingerprint;
        final long packet,fileId,offset,createdAt=System.nanoTime();
        volatile boolean directFailed;
        volatile Socket directSocket,pushedClient;
        volatile SSLSocket pushedSocket;
        final AtomicBoolean claimed=new AtomicBoolean();
        final CountDownLatch ready=new CountDownLatch(1),done=new CountDownLatch(1);
        PendingDownload(String deviceId,String fingerprint,long packet,long fileId,long offset){
            this.deviceId=deviceId;
            this.fingerprint=fingerprint;
            this.packet=packet;
            this.fileId=fileId;
            this.offset=offset;
        }
    }
    final Object gate=new Object();
    // Android/旧 JDK 的 receive() 持有 socket 自身监视器；发送绝不能争用这把阻塞锁。
    private final Object udpSendGate=new Object();
    final Map<String,Peer> peers=new LinkedHashMap<>();
    private final Set<InetSocketAddress> remembered=new LinkedHashSet<>();
    final Map<Long,Pending> pending=new HashMap<>();
    int outgoingActive;
    final Map<String,Integer> outgoingPeers=new HashMap<>();
    private final Map<String,Long> seen=new LinkedHashMap<>();
    final Map<String,Offer> offers=new HashMap<>();
    final List<PendingDownload> pendingDownloads=new ArrayList<>();
    static final int BATCH_FILE_LIMIT=64,BATCH_FILE_IDLE_MILLISECONDS=1500,BATCH_REQUEST_MILLISECONDS=3000;
    static final class FileConnection {
        Socket raw;
        SSLSocket tls;
        String deviceId,fingerprint;
        InetSocketAddress endpoint;
        int epoch,files;
        long idleSince;
        ScheduledFuture<?> idleTimeout;
        Transfer parkedBy;
    }
    final List<FileConnection> idleFileConnections=new ArrayList<>();
    volatile int concurrentReceiveLimit=3;
    java.util.function.LongConsumer verificationRead;
    java.util.function.ToLongFunction<File> receiveAvailableSpace=LanFileTransfer::availableSpace;
    final Map<File,Long> receiveReservations=new HashMap<>();
    public void setConcurrentReceiveLimit(int value){concurrentReceiveLimit=value>=1&&value<=6?value:3;}
    final Map<Socket,String> fileBatchPeers=new HashMap<>();

    /** 接收服务在 SAF 导出阶段取消时，网络步骤虽已完成，当前批量连接仍须立即丢弃。 */
    public void discardFileBatch(Peer peer) { fileTransfer.discardFileBatch(peer); }
    public void discardFileBatch(Transfer task) {fileTransfer.discardFileBatch(task);}

    final Set<String> activeSyncPeers=new HashSet<>();
    final Set<String> queuedIdleSync=new HashSet<>();
    final ExecutorService idleSyncWorkers=Executors.newFixedThreadPool(2,r->{Thread worker=new Thread(r,"feiq-idle-sync");worker.setDaemon(true);return worker;});
    final ExecutorService urgentSyncWorkers=Executors.newFixedThreadPool(4,r->{Thread worker=new Thread(r,"feiq-urgent-sync");worker.setDaemon(true);return worker;});
    static final class ReverseRequest {
        String deviceId,fingerprint;int port;Socket client,direct;
        ConnectionClass kind;
        final CountDownLatch ready=new CountDownLatch(1);
    }
    public static final class ConnectCancellation implements AutoCloseable {
        private volatile boolean cancelled;
        private Runnable callback;
        public boolean isCancelled(){return cancelled;}
        private void onCancel(Runnable action) {
            boolean run;
            synchronized(this){run=cancelled;if(!run)callback=action;}
            if(run)action.run();
        }
        private synchronized void detach(){callback=null;}
        @Override public void close() {
            Runnable action;
            synchronized(this){if(cancelled)return;cancelled=true;action=callback;callback=null;}
            if(action!=null)action.run();
        }
    }
    final Map<String,ReverseRequest> reverseRequests=new HashMap<>();
    final Set<String> activeReverseRequests=new HashSet<>();
    int transportEpoch;
    public int transportEpoch(){synchronized(gate){return transportEpoch;}}
    interface PeerConnector {void connect(Socket socket,InetSocketAddress target)throws IOException;}
    private PeerConnector peerConnector=(socket,target)->socket.connect(target,8000);
    PeerConnector discoveryConnector=(socket,target)->socket.connect(target,1200);
    static void closeSocket(Socket socket){try{socket.close();}catch(IOException ignored){}}
    Socket connectSocket(Socket socket,InetSocketAddress target,Set<Socket> registered,java.util.function.Consumer<Socket> beforeConnect,PeerConnector connector)throws IOException {
        if(loopback&&!target.getAddress().isLoopbackAddress())throw new IOException("测试模式不能访问局域网");
        SocketBinding binding=socketBinding;
        if(!loopback&&binding!=null&&!binding.allows(target.getAddress())){
            binding.bind(socket,target.getAddress());
            throw new IOException("目标不在当前物理局域网或共享子网内");
        }
        int epoch; synchronized(gate){epoch=transportEpoch;}
        if(beforeConnect!=null)beforeConnect.accept(socket);
        try {if(!loopback&&binding!=null)binding.bind(socket,target.getAddress());connector.connect(socket,target);return socket;}
        catch(IOException failure) {
            // 只重试建连，握手和业务请求不重放；取消、关停及切网不能借重试复活旧任务。
            if(closed||socket.isClosed()||loopback||binding==null||!binding.shouldRetryWithoutSourceBind(target.getAddress())||!binding.allows(target.getAddress()))throw failure;
            Socket retry=new Socket(Proxy.NO_PROXY);
            synchronized(gate) {
                if(closed||socket.isClosed()||epoch!=transportEpoch){closeSocket(retry);throw failure;}
                ConnectionClass kind=connectionClasses.get(socket);boolean outbound=outboundControls.contains(socket);
                String fingerprint=connectionFingerprints.get(socket);
                closeSocket(socket);registered.remove(socket);releaseConnection(socket);
                if(kind==null||!registerConnection(retry,kind,outbound)){closeSocket(retry);throw new ConnectionCapacityException();}
                registered.add(retry);if(fingerprint!=null)connectionFingerprints.put(retry,fingerprint);
            }
            try {
                // 重新登记传输/待发送/回连的 socket，取消操作必须能关闭第二次连接。
                if(beforeConnect!=null)beforeConnect.accept(retry);
                if(closed||retry.isClosed())throw new IOException("连接已取消");
                connector.connect(retry,target);return retry;
            } catch(IOException|RuntimeException retryFailure) {
                closeSocket(retry);synchronized(gate){registered.remove(retry);releaseConnection(retry);}
                retryFailure.addSuppressed(failure);throw retryFailure;
            }
        }
    }
    private static boolean isOfferCompleted(Offer offer) { return LanOfferStore.isOfferCompleted(offer); }
    public static boolean isUnconfirmedState(String state) { return LanOfferStore.isUnconfirmedState(state); }

    static int storedTimeoutMilliseconds(long size) { return LanFileTransfer.storedTimeoutMilliseconds(size); }
    public boolean hasActiveOutgoingTransfer(String peerId,long packet) { return offerStore.hasActiveOutgoingTransfer(peerId, packet); }
    public boolean hasActiveOutgoingTransfer(String peerId) { return offerStore.hasActiveOutgoingTransfer(peerId); }
    public boolean canCancelOutgoing(String peerId,long packet) { return offerStore.canCancelOutgoing(peerId, packet); }
    public boolean canCancelOutgoingFile(String peerId,long packet,int fileId) { return offerStore.canCancelOutgoingFile(peerId,packet,fileId); }
    public boolean cancelOutgoingFile(String peerId,long packet,int fileId,String knownState,boolean notify)throws IOException { return offerStore.cancelOutgoingFile(peerId,packet,fileId,knownState,notify); }
    public boolean hasUndeliveredOutgoing(String peerId,long packet,String state) { return offerStore.hasUndeliveredOutgoing(peerId, packet, state); }
    public boolean cancelOutgoing(String peerId,long packet)throws IOException { return offerStore.cancelOutgoing(peerId, packet); }
    public boolean cancelOutgoing(String peerId,long packet,String knownState,boolean notify)throws IOException { return offerStore.cancelOutgoing(peerId, packet, knownState, notify); }
    public boolean cancelUndeliveredOutgoing(String peerId,long packet,String state,boolean notify)throws IOException { return offerStore.cancelUndeliveredOutgoing(peerId, packet, state, notify); }

    public void cancelUndeliveredOutgoingForPeer(String peerId)throws IOException { offerStore.cancelUndeliveredOutgoingForPeer(peerId); }
    public void cancelUndeliveredOutgoingForPeer(String peerId,Collection<Long> unconfirmedPackets)throws IOException { offerStore.cancelUndeliveredOutgoingForPeer(peerId, unconfirmedPackets); }
    private void cancelReverseRequests(){fileTransfer.closeFileBatches(null);transportEpoch++;for(ReverseRequest request:reverseRequests.values())request.ready.countDown();reverseRequests.clear();}
    // 停止网络不能等待 gate 内尚未返回的系统绑定，连接集合支持独立关闭。
    final Set<Socket> connections=ConcurrentHashMap.newKeySet();
    enum ConnectionClass { CONTROL,DATA,TOOL }
    final Map<Socket,ConnectionClass> connectionClasses=new HashMap<>();
    final Set<Socket> outboundControls=new HashSet<>();
    int controlActive,dataActive,toolActive;
    static final class ConnectionCapacityException extends IOException {
        private static final long serialVersionUID=1L;
        ConnectionCapacityException(){super("连接额度暂满，请稍后重试");}
    }
    boolean registerConnection(Socket socket,ConnectionClass kind,boolean outbound) {
        synchronized(gate) {
            if(closed)return false;
            if(kind==ConnectionClass.DATA)while(dataActive>=12&&!idleFileConnections.isEmpty())fileTransfer.closeFileConnection(idleFileConnections.get(0));
            if(kind==ConnectionClass.CONTROL&&(controlActive>=32||outbound&&outboundControls.size()>=16)
                ||kind==ConnectionClass.DATA&&dataActive>=12||kind==ConnectionClass.TOOL&&toolActive>=12)return false;
            connections.add(socket);connectionClasses.put(socket,kind);
            if(kind==ConnectionClass.CONTROL){controlActive++;if(outbound)outboundControls.add(socket);}
            else if(kind==ConnectionClass.DATA)dataActive++;
            else toolActive++;
            return true;
        }
    }
    boolean moveConnection(Socket socket,ConnectionClass kind) {
        synchronized(gate) {
            ConnectionClass previous=connectionClasses.get(socket);if(closed||previous==null)return false;if(previous==kind)return true;
            if(kind==ConnectionClass.DATA)while(dataActive>=12&&!idleFileConnections.isEmpty())fileTransfer.closeFileConnection(idleFileConnections.get(0));
            if(kind==ConnectionClass.DATA&&dataActive>=12||kind==ConnectionClass.TOOL&&toolActive>=12)return false;
            if(previous==ConnectionClass.CONTROL){controlActive--;outboundControls.remove(socket);}
            else if(previous==ConnectionClass.DATA)dataActive--;else toolActive--;
            connectionClasses.put(socket,kind);
            if(kind==ConnectionClass.CONTROL)controlActive++;else if(kind==ConnectionClass.DATA)dataActive++;else toolActive++;
            return true;
        }
    }
    final Map<Socket,String> connectionFingerprints=new ConcurrentHashMap<>();
    final Set<Socket> probeSockets=ConcurrentHashMap.newKeySet();
    private final java.util.function.Consumer<String> transportRevoked=this::transportRevoked;
    private void transportRevoked(String fingerprint) {
        Set<Socket> closing=new HashSet<>();List<Runnable> notices=new ArrayList<>();List<CountDownLatch> signals=new ArrayList<>();
        synchronized(StoredOffers.writer){boolean removed=false;
        synchronized(gate){
            releaseQueue.removeReleases(item->fingerprint.equals(item.fingerprint));
            for(Map.Entry<Socket,String> entry:connectionFingerprints.entrySet())if(fingerprint.equals(entry.getValue())) {
                closing.add(entry.getKey());releaseConnection(entry.getKey());
            }
            for(Pending item:new ArrayList<>(pending.values()))if(fingerprint.equals(item.fingerprint)) {
                item.canceled=true;pending.remove(item.message.number);
                if(item.connectingSocket!=null){closing.add(item.connectingSocket);item.connectingSocket=null;}
                item.message.state="设备信任已撤销，未确认送达";Message snapshot=item.message.copy();notices.add(()->listener.message(item.peer,snapshot,true));
            }
            for(PendingDownload download:pendingDownloads)if(fingerprint.equals(download.fingerprint)) {
                if(download.directSocket!=null)closing.add(download.directSocket);
                if(download.pushedClient!=null)closing.add(download.pushedClient);
                signals.add(download.ready);signals.add(download.done);
            }
            Iterator<Offer> grants=offers.values().iterator();
            while(grants.hasNext()){Offer offer=grants.next();if(!fingerprint.equals(offer.fingerprint))continue;
                grants.remove();removed=true;offer.canceled=true;offer.progressVersion++;
                closing.addAll(offer.activeSockets);offer.activeSockets.clear();offer.activeStreams.clear();
                if(isOfferCompleted(offer))continue;
                offer.state="设备信任已撤销，已停止发送";int percent=offer.percent;notices.add(()->listener.fileProgress(offer.peer,offer.packet,offer.id,percent,"设备信任已撤销，已停止发送",0));
            }
            for(FileConnection idle:new ArrayList<>(idleFileConnections))if(fingerprint.equals(idle.fingerprint)) {
                idleFileConnections.remove(idle);if(idle.idleTimeout!=null)idle.idleTimeout.cancel(false);
                closing.add(idle.raw);closing.add(idle.tls);fileBatchPeers.remove(idle.raw);releaseConnection(idle.raw);
            }
            Iterator<ReverseRequest> requests=reverseRequests.values().iterator();
            while(requests.hasNext()) {
                ReverseRequest request=requests.next();if(!fingerprint.equals(request.fingerprint))continue;
                closing.add(request.direct);releaseConnection(request.direct);
                if(request.client!=null){closing.add(request.client);releaseConnection(request.client);}
                signals.add(request.ready);requests.remove();
            }
        }
        for(Socket socket:closing)closeSocket(socket);for(CountDownLatch signal:signals)signal.countDown();
        if(removed)try{offerStore.saveOffers();}catch(IOException error){listener.error("信任已撤销，邀请快照清理失败："+error.getMessage());}
        }
        if(!closed)for(Runnable notice:notices)notice.run();
    }
    private final Set<InetSocketAddress> pendingTcpTargets=new LinkedHashSet<>();
    private final Set<InetSocketAddress> activeTcpProbes=new HashSet<>();
    private static final class ProbeCooldown {int failures;long next;}
    private final Map<InetSocketAddress,ProbeCooldown> probeCooldowns=new HashMap<>();
    private final Semaphore probeSlots=new Semaphore(4);
    private final ExecutorService coldProbeWorkers=Executors.newFixedThreadPool(2,r->{Thread t=new Thread(r,"feiq-cold-probe");t.setDaemon(true);return t;});
    private final AtomicBoolean tcpFallbackScheduled=new AtomicBoolean();
    final AtomicLong sequence=new AtomicLong(new SecureRandom().nextInt(0x3fffffff));
    final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    final ExecutorService fileWorkers=Executors.newFixedThreadPool(24);
    final ExecutorService controlWorkers=Executors.newFixedThreadPool(16);
    final ExecutorService messageWorkers=Executors.newFixedThreadPool(6);
    final ExecutorService probeWorkers=Executors.newFixedThreadPool(4,r->{Thread t=new Thread(r,"feiq-probe");t.setDaemon(true);return t;});
    final Listener listener;
    final boolean loopback;
    final int port;
    final String login, host;
    String deviceId;
    SecureIdentity security;
    public interface Source {
        String key();String name();long size();long modified();InputStream open(long offset)throws IOException;
        default boolean verifiedUnchanged()throws IOException{return false;}
        default String relativePath(){return null;}
    }
    public interface SourceResolver { Source resolve(String key)throws IOException; }
    SourceResolver sourceResolver;
    public void setSourceResolver(SourceResolver resolver){if(started)throw new IllegalStateException("需在启动前设置文件来源");sourceResolver=resolver;}

    File dataRoot;
    static final int COMPLETED_OFFER_FLUSH_COUNT=32,COMPLETED_OFFER_FLUSH_DELAY=250;
    int unflushedOfferCompletions;
    ScheduledFuture<?> offerFlush;
    public static final int MIN_FILE_LIMIT=100,MAX_FILE_LIMIT=50000;
    volatile int pendingFileLimit=10000;
    public void setPendingFileLimit(int value){pendingFileLimit=value>=MIN_FILE_LIMIT&&value<=MAX_FILE_LIMIT?value:10000;}
    public void awaitSendSlot(Transfer task)throws IOException { offerStore.awaitSendSlot(task); }
    public void checkOfferCapacity(int count)throws IOException { offerStore.checkOfferCapacity(count); }

    public SecureIdentity security(){return security;}
    public void configureSecurity(File root,SecureIdentity.Confirmation confirmation)throws IOException{configureSecurity(root,new SecureIdentity(root),confirmation);}
    public void configureSecurity(File root,SecureIdentity identity,SecureIdentity.Confirmation confirmation)throws IOException{
        if(started)throw new IllegalStateException("安全身份必须在启动前配置");
        dataRoot=root;
        security=identity;
        security.confirmation=confirmation;
        security.observeRevocation(transportRevoked);
        synchronized(StoredOffers.writer){offerStore.restoreOffers();}
    }
    public String forgetSecurity(Peer peer)throws IOException{
        return security.forget(peer.deviceId);
    }
    boolean offersPersistingClosed,completionJournalCleanupPending,deliveryDirty;

    private void flushOfferCompletions() { offerStore.flushOfferCompletions(); }
    private void storeOfferCompletion(Offer offer)throws IOException { offerStore.storeOfferCompletion(offer); }

    static final class SnapshotRow {
        final long packet,size,modified,expires;final int id,percent;
        final String origin,device,fingerprint,sha,address,login,host,name,group,peer,state,messageState;
        SnapshotRow(Offer offer,long wall,long monotonic,String terminalState) {
            packet=offer.packet;id=(int)offer.id;origin=offer.storedOrigin;size=offer.size;modified=offer.modified;
            expires=wall+TimeUnit.NANOSECONDS.toMillis(offer.expires-monotonic);device=offer.deviceId;fingerprint=offer.fingerprint;sha=offer.sha256;
            InetSocketAddress endpoint=offer.peer.endpoint;address=endpoint.getAddress().getHostAddress()+":"+endpoint.getPort();login=offer.peer.login;
            host=offer.peer.host;name=offer.peer.name;group=offer.peer.group;peer=offer.peer.id();
            state=terminalState!=null?terminalState:offer.stored?"对方已校验保存":offer.state;percent=offer.stored?100:offer.percent;messageState=offer.message==null?offer.storedMessageState:offer.message.state;
        }
    }

    public static void cancelStoredOffers(File root,String peerId,Collection<Long> packets)throws IOException { LanOfferStore.cancelStoredOffers(root, peerId, packets); }
    public void restoreOutgoingStates(Map<String,String> states)throws IOException { offerStore.restoreOutgoingStates(states); }
    public void replayCompletedOutgoingStates() { offerStore.replayCompletedOutgoingStates(); }

    volatile String avatar="default";
    public void setAvatar(String value) {String normalized=Protocol.normalizeAvatar(value);if(normalized==null)throw new IllegalArgumentException("头像数据无效");avatar=normalized;}
    public void setDeviceId(String value) {
        if(started)throw new IllegalStateException("需在启动前设置身份");
        deviceId=Protocol.normalizeDeviceId(value);
    }
    public void rememberPeers(Collection<Peer> saved) {
        synchronized(gate) { for(Peer peer:saved) if(peers.size()<1000 && (!loopback || peer.endpoint.getAddress().isLoopbackAddress())) { peer.conversationId=peer.id();peers.put(peer.id(),peer); } }
    }
    public volatile String nickname, group;
    volatile DatagramSocket udp;
    private volatile ServerSocket tcp;
    volatile boolean closed,started,networkAvailable;
    private final AtomicBoolean transportStopped=new AtomicBoolean();
    private boolean cleanupStarted;
    private volatile String networkStatus="网络已断开，等待 Wi-Fi、热点或以太网恢复";
    private Object networkKey;
    private volatile long refreshAt;
    private long lastMaintenance=System.currentTimeMillis();
    public boolean networkAvailable() { return !closed && networkAvailable; }
    public String networkStatus() { return networkStatus; }
    public String networkDescription(){try{return loopback?"回环测试":socketBinding==null?"未选择物理网络":socketBinding.description();}catch(IOException error){return error.getMessage();}}
    public int port() { return port; }

    public LanNode(int port,boolean loopback,String login,String host,String nickname,String group,Listener listener) {
        if (port<1024 || port>65535) throw new IllegalArgumentException("端口须为 1024–65535");
        this.port=port; this.loopback=loopback; this.login=Protocol.field(login); this.host=Protocol.field(host);
        this.nickname=nickname; this.group=group; this.listener=listener;
    }
    public void start() throws IOException {
        if (closed || started) throw new IOException("服务已启动或关闭");
        started=true;
        try {
            refresh();
            timer.scheduleWithFixedDelay(this::tick,1,1,TimeUnit.SECONDS);
        } catch (IOException | RuntimeException e) { close(); throw e; }
    }
    private void ensureListener() throws IOException {
        synchronized(gate) {
            if(closed||tcp!=null)return;
            ServerSocket next=new ServerSocket();
            tcp=next;
            try {
                if(closed){next.close();tcp=null;return;}
                // Android/Linux 会保留已关闭 TCP 的 TIME_WAIT；允许重开原端口，不启用 UDP 端口共享。
                next.setReuseAddress(true);
                next.bind(new InetSocketAddress(InetAddress.getByName(loopback?"127.0.0.1":"0.0.0.0"),port),4);
                if(closed){next.close();tcp=null;return;}
            }catch(IOException|RuntimeException error){tcp=null;next.close();throw error;}
            Thread accept=new Thread(this::acceptLoop,"feiq-files");accept.setDaemon(true);accept.start();
        }
    }
    private void networkState(boolean available,String reason) {
        if(closed || (networkAvailable==available && networkStatus.equals(reason)))return;
        networkAvailable=available;networkStatus=reason;listener.networkStateChanged(available,reason);
    }
    private void switchNetwork(Object key) throws IOException {
        synchronized(StoredOffers.writer){
        synchronized(gate){if(closed||(Objects.equals(key,networkKey)&&(key==null||udp!=null)))return;}
        flushOfferCompletions();
        synchronized(gate) {
            if(closed || (Objects.equals(key,networkKey) && (key==null || udp!=null)))return;
            if(security!=null)security.cancelConfirmations();
            synchronized(udpSendGate) {
                DatagramSocket old=udp;udp=null;networkKey=null;
                if(old!=null)old.close();
                // 旧网的在线证据、重发和文件授权不能带到新网；已落盘的接收断点保留。
                for(Peer peer:peers.values()){peer.online=false;peer.misses=0;peer.nextSync=null;}
                for(Pending p:pending.values()){p.message.state="网络已切换，未确认送达";listener.message(p.peer,p.message.copy(),true);}pending.clear();
                for(Socket socket:new ArrayList<>(connections)){closeSocket(socket);releaseConnection(socket);}
                for(PendingDownload pd:pendingDownloads){pd.ready.countDown();pd.done.countDown();}pendingDownloads.clear();
                cancelReverseRequests();
                pendingTcpTargets.clear();
                probeCooldowns.clear();
                listener.networkReset();
                listener.peersChanged();
                networkState(false,"网络已断开，等待 Wi-Fi、热点或以太网恢复");
                if(key==null)return;
                DatagramSocket next=new DatagramSocket(null);
                // 先登记正在绑定的 socket，服务销毁时也能立即释放它；发送仍由 udpSendGate 串行。
                udp=next;
                try {
                    if(closed){next.close();udp=null;return;}
                    next.setReuseAddress(false);next.setBroadcast(!loopback);
                    next.bind(new InetSocketAddress(InetAddress.getByName(loopback?"127.0.0.1":"0.0.0.0"),port));
                    // Network.bindSocket 会访问 socket 监视器，必须在 receive 开始前完成，不能重绑阻塞中的旧 socket。
                    if(!loopback && socketBinding!=null)try{socketBinding.bind(next);}
                    catch(IOException e){udp=null;next.close();networkState(false,e.getMessage());return;}
                    if(closed){next.close();udp=null;return;}
                    networkKey=key;
                    Thread rx=new Thread(()->receiveLoop(next),"feiq-udp");rx.setDaemon(true);rx.start();
                } catch(IOException | RuntimeException e) {udp=null;next.close();throw e;}
            }
        }}
    }
    public List<Peer> peers() { synchronized (gate) { return new ArrayList<>(peers.values()); } }
    public static InetSocketAddress endpoint(String text) throws IOException {
        String[] parts=text.trim().split(":",-1); if (parts.length>2) throw new IOException("请输入 IPv4 地址，可附加 :端口");
        String[] octets=parts[0].split("\\.",-1); if (octets.length!=4) throw new IOException("请输入完整 IPv4 地址");
        byte[] ip=new byte[4];
        try {
            for (int i=0;i<4;i++) {
                if (!octets[i].matches("[0-9]{1,3}")) throw new NumberFormatException();
                int n=Integer.parseInt(octets[i]);
                if (n>255) throw new NumberFormatException();
                ip[i]=(byte)n;
            }
            int p=parts.length==2?Integer.parseInt(parts[1]):2425; if (p<1024 || p>65535) throw new NumberFormatException();
            InetAddress address=InetAddress.getByAddress(ip);
            if (address.isAnyLocalAddress() || address.isMulticastAddress() || (ip[0]&255)==255) throw new NumberFormatException();
            return new InetSocketAddress(address,p);
        } catch (IllegalArgumentException e) { throw new IOException("IPv4 地址或端口无效"); }
    }
    byte[] encode(int command,String body,String extra) {
        int mode=command&255;
        return Protocol.encode(sequence.incrementAndGet(),login,host,command|Protocol.UTF8,body,extra,deviceId,mode==Protocol.ENTRY
            ||mode==Protocol.ANSWER||mode==Protocol.ABSENCE?avatar:null,security==null?null:security.fingerprint);
    }
    private byte[] withPort(byte[] bytes) {
        byte[] suffix=("FQPORT="+port+"\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] wire=Arrays.copyOf(bytes,bytes.length+suffix.length);
        System.arraycopy(suffix,0,wire,bytes.length,suffix.length);
        return wire;
    }
    void send(byte[] bytes,InetSocketAddress to) throws IOException {
        if (!(to.getAddress() instanceof Inet4Address) || (loopback && !to.getAddress().isLoopbackAddress())) throw new IOException("无效的目标地址");
        synchronized(udpSendGate) {
            if(closed || udp==null)throw new IOException(networkStatus);
            if(!loopback && socketBinding!=null && !socketBinding.allows(to.getAddress()))throw new IOException("目标不在当前局域网内，请重新发现设备");
            byte[] wire=withPort(bytes);
            if(!loopback&&socketBinding!=null)socketBinding.send(udp,wire,to);else udp.send(new DatagramPacket(wire,wire.length,to));
        }
    }
    boolean routeAllowed(InetAddress address) {
        if(!(address instanceof Inet4Address))return false;
        if(loopback)return address.isLoopbackAddress();
        if(socketBinding==null)return true;
        try{return socketBinding.allows(address);}catch(IOException e){return false;}
    }
    public void probe(InetSocketAddress to) throws IOException {
        probe(to,false,true);
    }
    private void probe(InetSocketAddress to,boolean broadcast) throws IOException {
        probe(to,broadcast,false);
    }
    private void probe(InetSocketAddress to,boolean broadcast,boolean urgent) throws IOException {
        IOException udpFailure=null;
        try {
            send(encode(Protocol.ENTRY|Protocol.CAP_UTF8|Protocol.FILE,Protocol.field(nickname),Protocol.field(group)),to);
        } catch(IOException error) {udpFailure=error;}
        if(!broadcast && started && heartbeatRetry>=TimeUnit.SECONDS.toNanos(1) && routeAllowed(to.getAddress())) {
            synchronized(gate) {
                if(urgent)probeCooldowns.remove(to);
                ProbeCooldown cooldown=probeCooldowns.get(to);
                if(cooldown!=null&&System.nanoTime()-cooldown.next<0){if(udpFailure!=null)throw udpFailure;return;}
                if(!closed && udp!=null && (pendingTcpTargets.size()<256 || pendingTcpTargets.contains(to))) {
                    pendingTcpTargets.add(to);
                    scheduleTcpFallback();
                    return;
                }
            }
        }
        if(udpFailure!=null)throw udpFailure;
    }
    public void rememberEndpoints(Collection<InetSocketAddress> endpoints) {
        synchronized(gate) {
            for(InetSocketAddress endpoint:endpoints) {
                if(remembered.size()>=2000) break;
                if(endpoint!=null && endpoint.getAddress() instanceof Inet4Address && endpoint.getPort()>=1024 && (!loopback || endpoint.getAddress().isLoopbackAddress())) remembered.add(endpoint);
            }
        }
    }
    public void refresh() throws IOException {
        revalidate();fastRefreshUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);refreshNow(true);
    }
    private synchronized void refreshNow(boolean urgent) throws IOException {
        if(closed || !started)return;
        refreshAt=System.nanoTime();
        Object key=this;
        if(!loopback && socketBinding!=null) {
            socketBinding.changed();
            try {key=socketBinding.networkKey();}
            catch(IOException e){switchNetwork(null);networkState(false,e.getMessage());return;}
        }
        String transport="TCP";
        try { ensureListener();transport="UDP";switchNetwork(key); }
        catch(IOException e) {
            switchNetwork(null);
            fastRefreshUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            // 升级后的端口释放、切网和 VPN 初始化可能短暂失败，保留服务等待恢复。
            networkState(false,(e instanceof BindException?"本地 "+transport+" 端口 "+port+" 暂不可用，正在重试：":"局域网暂不可用，正在重试：")+e.getMessage());
            return;
        }
        if(key==null){networkState(false,"网络已断开，等待 Wi-Fi、热点或以太网恢复");return;}
        if(udp==null)return;
        Set<InetAddress> addresses=new HashSet<>();
        if (!loopback) {
            Collection<InetAddress> physical;
            try{physical=socketBinding==null?null:socketBinding.broadcasts();}
            catch(IOException e){switchNetwork(null);networkState(false,e.getMessage());return;}
            if(physical==null)throw new IOException("未配置物理局域网，已停止广播");
            addresses.addAll(physical);
        }
        boolean broadcastSent=loopback;
        for (InetAddress address:addresses) {
            try {probe(new InetSocketAddress(address,port),true);broadcastSent=true;}
            catch(IOException ignored) { }
        }
        Set<InetSocketAddress> targets;
        synchronized(gate) {
            targets=new LinkedHashSet<>(remembered);
            // 发现补包不改心跳计时；连续刷新既不能推迟判离线，也不能重复累计尚未超时的探测。
            for(Peer peer:peers.values())targets.add(peer.endpoint);
        }
        for(InetSocketAddress target:targets) {
            try {probe(target,false,urgent);} catch(IOException ignored) { }
        }
        networkState(true,broadcastSent?"":"广播受限，可手动添加 IP");
    }
    private boolean isSelf(Protocol.Packet packet,InetSocketAddress from) {
        return (deviceId!=null&&deviceId.equals(packet.deviceId))||(packet.login.equals(login)&&packet.host.equals(host)&&(packet.replyPort>0?packet.replyPort:from.getPort())==port);
    }
    private void receiveLoop(DatagramSocket source) {
        byte[] buffer=new byte[60001];
        while (!closed && !source.isClosed()) try {
            DatagramPacket datagram=new DatagramPacket(buffer,buffer.length); source.receive(datagram);
            if(!loopback && socketBinding!=null && !socketBinding.allows(datagram.getAddress()))continue;
            Protocol.Packet packet=Protocol.parse(Arrays.copyOf(datagram.getData(),datagram.getLength()));
            if (packet==null || !(datagram.getAddress() instanceof Inet4Address)) continue;
            if (isSelf(packet,new InetSocketAddress(datagram.getAddress(),datagram.getPort()))) continue;
            synchronized(gate) {if(source==udp){probeCooldowns.keySet().removeIf(target->target.getAddress().equals(datagram.getAddress()));handle(packet,new InetSocketAddress(datagram.getAddress(),datagram.getPort()));}}
        } catch (IOException e) { if (!closed && source==udp) { networkChanged(); try { Thread.sleep(100); } catch (InterruptedException stop) { return; } } }
          catch (RuntimeException e) { if (!closed) listener.error("消息处理失败："+e.getMessage()); }
    }
    Peer upsertPeer(Protocol.Packet p,InetSocketAddress from,boolean authenticated) {
        synchronized (gate) {
            if(closed)return null;
            String pin=security==null?null:security.trustedFingerprint(p.deviceId);
            if(authenticated&&pin==null||pin!=null&&!pin.equals(p.fingerprint))return null;
            Peer peer=new Peer(from,p.login,p.host,p.login,"我的局域网");
            Peer existing=null;
            if(p.deviceId!=null) for(Peer candidate:peers.values()) if(p.deviceId.equals(candidate.deviceId)) { existing=candidate;break; }
            if(pin!=null&&!authenticated){
                if(p.mode()==Protocol.EXIT)return null;
                if(existing!=null&&p.avatar!=null&&!p.avatar.equals(existing.avatar)&&existing.avatarDigest!=null&&existing.avatarDigest.equals(SecureIdentity.hash(p.avatar.getBytes(java.nio.charset.StandardCharsets.UTF_8)))){
                    existing.avatar=p.avatar;listener.peersChanged();
                }
                peer.deviceId=p.deviceId;peer.fingerprint=pin;peer.avatar=p.avatar;peer.utf8=true;
                sessions.scheduleSync(peer,existing!=null&&!existing.endpoint.equals(from));return peer;
            }
            if(existing==null) for(Peer candidate:peers.values())
                if(candidate.endpoint.equals(from) && candidate.login.equals(p.login) && (p.deviceId==null || candidate.deviceId==null
                    || candidate.deviceId.equals(p.deviceId))) {
                    existing=candidate;
                    break;
                }
            // 地址兼容只用于旧联系人，缺少身份的明文不能进入已配对会话。
            if(security!=null&&existing!=null){
                String existingPin=security.trustedFingerprint(existing.deviceId);
                if(existingPin!=null&&(!Objects.equals(p.deviceId,existing.deviceId)||!existingPin.equals(p.fingerprint)))return null;
            }
            peer.deviceId=p.deviceId;
            if (existing!=null) peer=existing;
            else { if (peers.size()>=1000) return null; peers.put(peer.id(),peer); }
            // 旧会话保留本地主键，历史、草稿和已下载文件路径无需破坏性迁移。
            peer.conversationId=peer.id(); if(p.deviceId!=null)peer.deviceId=p.deviceId;
            peer.endpoint=from;peer.login=p.login;peer.host=p.host;
            if (p.mode()==Protocol.ENTRY || p.mode()==Protocol.ANSWER || p.mode()==Protocol.ABSENCE) {
                peer.fingerprint=p.fingerprint;
                if(authenticated)peer.avatarDigest=p.avatarDigest;
                if(p.avatar!=null) peer.avatar=p.avatar;
                peer.name=p.body.trim().isEmpty()?p.login:Protocol.prefix(p.body,128);
                if(authenticated||!p.extra.trim().isEmpty()||existing==null)peer.group=Protocol.prefix(p.extra,128);
            } else if(p.fingerprint!=null)peer.fingerprint=p.fingerprint;
            peer.utf8|=(p.command&(Protocol.UTF8|Protocol.CAP_UTF8))!=0; peer.online=p.mode()!=Protocol.EXIT; peer.lastSeen=System.nanoTime(); peer.misses=0;
            listener.peersChanged();
            return peer;
        }
    }
    void handle(Protocol.Packet p,InetSocketAddress from) throws IOException {
        handle(p,p.replyPort>0?new InetSocketAddress(from.getAddress(),p.replyPort):from,false);
    }
    void handle(Protocol.Packet p,InetSocketAddress from,boolean secure) throws IOException {
        if(secure&&p.mode()==Protocol.RELEASE&&p.body.startsWith("cancel:")) {
            Protocol.Cancellation cancellation=Protocol.parseCancellation(p.body);
            if(cancellation==null)return;
            Peer sender=null;
            synchronized(gate) {
                if(closed||!security.isTrusted(p.deviceId,p.fingerprint))return;
                for(Peer peer:peers.values())if(Objects.equals(peer.deviceId,p.deviceId)&&Objects.equals(peer.fingerprint,p.fingerprint)){sender=peer;break;}
            }
            if(sender!=null) {
                if(cancellation.fileId==null)listener.offerCanceled(sender,cancellation.packet);
                else listener.offerFileCanceled(sender,cancellation.packet,cancellation.fileId);
            }
            return;
        }
        if(closed)return;
        boolean discovery=p.mode()==Protocol.ENTRY||p.mode()==Protocol.ANSWER||p.mode()==Protocol.ABSENCE||p.mode()==Protocol.EXIT;
        if(!discovery&&!(secure&&(p.mode()==Protocol.MESSAGE||p.mode()==Protocol.RELEASE)))return;
        if (p.mode()==Protocol.RELEASE) {
            synchronized(StoredOffers.writer){
                if(!security.isTrusted(p.deviceId,p.fingerprint))return;
                if(p.body.startsWith("stored:")) {
                    String[] fields=p.body.substring(7).split(":",-1);
                    if(fields.length!=3||!fields[0].matches("[0-9]+")||!fields[1].matches("[0-9]+")||!SecureIdentity.validFingerprint(fields[2]))return;
                    long packet;int id;
                    try {packet=Long.parseLong(fields[0]);id=Integer.parseInt(fields[1]);}catch(NumberFormatException ignored){return;}
                    if(packet<=0)return;
                    Offer offer;synchronized(gate){offer=offers.get(packet+":"+id);}
                    if(offer!=null&&!offer.stored&&!offer.canceled&&Objects.equals(offer.deviceId,p.deviceId)&&Objects.equals(offer.fingerprint,p.fingerprint)&&offer.sha256.equals(fields[2]))
                        storeOfferCompletion(offer);
                    return;
                }
                long packet;Integer rejectedFileId=null;
                if(p.body.startsWith("reject:")) {
                    String[] fields=p.body.substring(7).split(":",-1);
                    if(fields.length!=2||!fields[0].matches("[0-9]+")||!fields[1].matches("[0-9]+"))return;
                    try {packet=Long.parseLong(fields[0]);rejectedFileId=Integer.parseInt(fields[1]);}catch(NumberFormatException ignored){return;}
                    if(packet<=0)return;
                } else try {packet=Long.parseLong(p.body);}catch(NumberFormatException ignored){return;}
                List<Map.Entry<String,Offer>> refused=new ArrayList<>();
                Map<String,Offer> remaining;
                synchronized(gate){
                for(Map.Entry<String,Offer> entry:offers.entrySet()) {
                    Offer offer=entry.getValue();
                    if(offer.packet==packet&&(rejectedFileId==null||offer.id==rejectedFileId)&&Objects.equals(offer.deviceId,p.deviceId)&&Objects.equals(offer.fingerprint,p.fingerprint)&&!isOfferCompleted(offer))refused.add(entry);
                }
                if(refused.isEmpty())return;
                remaining=new HashMap<>(offers);
                for(Map.Entry<String,Offer> entry:refused)remaining.remove(entry.getKey());}
                offerStore.saveRejections(remaining,refused);
                for(Map.Entry<String,Offer> entry:refused) {
                    Offer offer=entry.getValue();List<Socket> sockets;long version;int percent;
                    synchronized(gate){offers.remove(entry.getKey());offer.canceled=true;offer.state="对方已拒绝";version=++offer.progressVersion;percent=offer.percent;
                        sockets=new ArrayList<>(offer.activeSockets);offer.activeSockets.clear();offer.activeStreams.clear();}
                    for(Socket socket:sockets)closeSocket(socket);offerStore.progress(offer,version,percent,"对方已拒绝");
                }
                return;
            }
        }
        synchronized(gate){
            Peer peer=upsertPeer(p,from,secure);
            if(peer==null)return;
            if (p.mode()==Protocol.ENTRY) {
                try { send(encode(Protocol.ANSWER|Protocol.FILE|Protocol.CAP_UTF8|(peer.utf8?Protocol.UTF8:0),Protocol.field(nickname),Protocol.field(group)),from); } catch (IOException ignored) { }
            }
            if (p.mode()!=Protocol.MESSAGE) return;
            String key=peer.id()+":"+p.number;
            if (seen.containsKey(key)) return;
            if (seen.size()>=8192) seen.remove(seen.keySet().iterator().next());
            seen.put(key,System.nanoTime());
            Message m=new Message(); m.number=p.number; m.time=System.currentTimeMillis(); m.text=p.body; m.state="已收到";
            if(p.replyPacket>0&&(Objects.equals(p.replyDeviceId,deviceId)||Objects.equals(p.replyDeviceId,peer.deviceId))){m.replyPacket=p.replyPacket;m.replyOutgoing=Objects.equals(p.replyDeviceId,deviceId);}
            if ((p.command&Protocol.FILE)!=0) m.files=Protocol.parseFiles(p.extra);
            listener.message(peer,m,false);
        }
    }
    public Message sendMessage(Peer peer,String text,List<File> paths) throws IOException {
        return sendMessage(peer,text,paths,null);
    }
    public Message sendReply(Peer peer,String text,List<File> paths,Message reference,Transfer task)throws IOException {return offerStore.sendMessage(peer,text,paths,null,Collections.emptyMap(),task,reference);}
    public Message sendFiles(Peer peer,List<File> paths,Map<String,String> relatives)throws IOException { return offerStore.sendFiles(peer, paths, relatives); }
    public Message sendFiles(Peer peer,List<File> paths,Map<String,String> relatives,Transfer task)throws IOException {return offerStore.sendMessage(peer,"",paths,null,relatives,task);}
    public Message sendFiles(Peer peer,List<File> paths,Map<String,String> relatives,Transfer task,Message reply)throws IOException {return offerStore.sendMessage(peer,"",paths,null,relatives,task,reply);}
    public Message sendSources(Peer peer,List<Source> sources)throws IOException { return offerStore.sendSources(peer, sources); }
    public Message sendSources(Peer peer,List<Source> sources,Transfer task)throws IOException {return offerStore.sendSources(peer,sources,task);}
    public Message sendSources(Peer peer,List<Source> sources,Transfer task,Message reply)throws IOException {return offerStore.sendSources(peer,sources,task,reply);}

    public Message retryMessage(Peer peer,Message original) throws IOException {
        return retryMessage(peer,original,transportEpoch(),false);
    }
    public boolean isPeerTrusted(Peer peer) { return security!=null&&security.isTrusted(peer.deviceId,peer.fingerprint); }
    public int pendingMessageCount() { synchronized(gate){return pending.size();} }
    public Message retryMessage(Peer peer,Message original,int epoch,boolean requireTrust) throws IOException { return offerStore.retryMessage(peer, original, epoch, requireTrust); }
    public Message retryMessage(Peer peer,Message original,int epoch,boolean requireTrust,java.util.function.BooleanSupplier valid) throws IOException { return offerStore.retryMessage(peer, original, epoch, requireTrust, valid); }
    private Message sendMessage(Peer peer,String text,List<File> paths,Message original) throws IOException { return offerStore.sendMessage(peer, text, paths, original); }
    private Message sendMessage(Peer peer,String text,List<File> paths,Message original,Map<String,String> relatives) throws IOException { return offerStore.sendMessage(peer, text, paths, original, relatives); }

    private void tick() {
        if (closed) return;
        try {
            long now=System.nanoTime(); boolean changed=false; List<InetSocketAddress> probes=new ArrayList<>(); List<Peer> syncTargets=new ArrayList<>(),idleTargets=new ArrayList<>();
            long wall=System.currentTimeMillis();if(!loopback&&wall-lastMaintenance>30000){switchNetwork(null);networkDirty.set(true);}lastMaintenance=wall;
            boolean dirty=networkDirty.getAndSet(false);
            long interval=now-fastRefreshUntil<0?TimeUnit.SECONDS.toNanos(1):TimeUnit.SECONDS.toNanos(networkAvailable?30:3);
            if(dirty || now-refreshAt>=interval)refreshNow(dirty);
            List<Offer> expired=new ArrayList<>();synchronized (gate) {
                Iterator<Pending> it=pending.values().iterator();
                while (it.hasNext()) {
                    Pending p=it.next(); if (p.canceled||p.sending.get()||p.transmitting.get()||p.delivered||now-p.last<TimeUnit.SECONDS.toNanos(2)) continue;
                    if (p.attempts>=4) { it.remove(); p.message.state="未确认送达，请检查网络后重发";listener.message(p.peer,p.message.copy(),true); }
                }
                seen.entrySet().removeIf(e->now-e.getValue()>TimeUnit.MINUTES.toNanos(10));
                offers.entrySet().removeIf(entry->{Offer offer=entry.getValue();if(offer.expires>=now||!offer.activeSockets.isEmpty())return false;offer.canceled=true;expired.add(offer);return true;});
                // 切网不会发送退出通知；只按实际发出且未获回应的探测判离线，休眠或计时器延后不会误判。
                long verify=verifyFrom;
                for (Peer p:peers.values()) {
                    if (!p.online) {
                        if (networkAvailable && now-p.probed>=heartbeatRetry) { p.probed=now; probes.add(p.endpoint); }
                        continue;
                    }
                    if (security!=null && heartbeatRetry>=TimeUnit.SECONDS.toNanos(1) && p.deviceId!=null && p.fingerprint!=null && security.isTrusted(p.deviceId,p.fingerprint)) {
                        if(pending.values().stream().anyMatch(item->p.deviceId.equals(item.deviceId))||pendingDownloads.stream().anyMatch(item->p.deviceId.equals(item.deviceId))||
                            pendingReleases.values().stream().anyMatch(item->p.deviceId.equals(item.deviceId))||reverseRequests.values().stream().anyMatch(item->p.deviceId.equals(item.deviceId)))syncTargets.add(p);
                        else if(idleSyncDue(p,now))idleTargets.add(p);
                    }
                    boolean verifying=p.lastSeen-verify<0;
                    if ((!verifying && now-p.lastSeen<heartbeatIdle) || now-p.probed<heartbeatRetry) continue;
                    if (p.misses>=(verifying?verifyMisses:idleMisses)) { p.online=false; p.misses=0; changed=true; }
                    else { p.probed=now; p.misses++; probes.add(p.endpoint); }
                }
            }
            for(Offer offer:expired)offerStore.endOffer(offer,"邀请已过期，请重新发送");
            sessions.schedulePending();
            for (InetSocketAddress target:probes) try { probe(target,false); } catch (IOException ignored) { }
            for (Peer target:syncTargets) sessions.scheduleSync(target);
            for (Peer target:idleTargets) sessions.scheduleSync(target,false,true);
            retryReleases();
            if (changed) listener.peersChanged();
        } catch (IOException | RuntimeException e) { if (!closed) listener.error("网络维护失败："+e.getMessage()); }
    }
    private void scheduleTcpFallback() {
        if(closed||!started||!tcpFallbackScheduled.compareAndSet(false,true))return;
        try {timer.schedule(this::runTcpFallback,150,TimeUnit.MILLISECONDS);}
        catch(RejectedExecutionException e){tcpFallbackScheduled.set(false);}
    }
    private void runTcpFallback() {
        tcpFallbackScheduled.set(false);
        if(closed||!started)return;
        List<InetSocketAddress> batch=new ArrayList<>();
        synchronized(gate) {
            if(pendingTcpTargets.isEmpty())return;
            for(InetSocketAddress target:pendingTcpTargets) if(activeTcpProbes.add(target))batch.add(target);
            pendingTcpTargets.clear();
        }
        for(InetSocketAddress target:batch) {
            boolean cold;int epoch;
            synchronized(gate){cold=peers.values().stream().noneMatch(peer->peer.endpoint.equals(target));epoch=transportEpoch;}
            try {
                (cold?coldProbeWorkers:probeWorkers).execute(()->{
                    boolean acquired=false;
                    try {probeSlots.acquire();acquired=true;synchronized(gate){if(closed||epoch!=transportEpoch)return;}probeTcp(target);}
                    catch(InterruptedException stopped){Thread.currentThread().interrupt();}
                    finally {if(acquired)probeSlots.release();synchronized(gate){activeTcpProbes.remove(target);}}
                });
            } catch(RejectedExecutionException e) {
                synchronized(gate){activeTcpProbes.remove(target);}
            }
        }
    }
    private void probeTcp(InetSocketAddress target) {
        if(closed||!started)return;
        if(loopback&&!target.getAddress().isLoopbackAddress())return;
        try {if(!loopback&&socketBinding!=null&&!socketBinding.allows(target.getAddress()))return;}
        catch(IOException ignored){return;}
        Peer known=null;
        synchronized(gate) {
            if(closed)return;
            for(Peer candidate:peers.values())if(candidate.endpoint.equals(target)){known=candidate;break;}
            long now=System.nanoTime();
            ProbeCooldown cooldown=probeCooldowns.get(target);if(cooldown!=null&&now-cooldown.next<0)return;
            if(known!=null&&known.online&&known.misses==0&&known.lastSeen-verifyFrom>=0&&now-known.lastSeen<TimeUnit.SECONDS.toNanos(1))return;
        }
        boolean connected=false, discovered=false;
        Socket socket=new Socket(Proxy.NO_PROXY);
        synchronized(gate){
            if(!registerConnection(socket,ConnectionClass.CONTROL,true)){closeSocket(socket);return;}
            probeSockets.add(socket);
        }
        try {
            socket=connectSocket(socket,target,probeSockets,null,discoveryConnector);
            Socket active=socket;connected=true;active.setSoTimeout(1500);
            OutputStream out=active.getOutputStream();
            out.write(new byte[]{'F','Q','D','\n'});
            SecureIdentity.writeFrame(out,withPort(encode(Protocol.ENTRY|Protocol.CAP_UTF8|Protocol.FILE,Protocol.field(nickname),Protocol.field(group))));
            RequestInput input=new RequestInput(active);input.begin(1500);
            Protocol.Packet packet=Protocol.parse(SecureIdentity.readFrame(input,60000));
            if(packet!=null&&(packet.mode()==Protocol.ANSWER||packet.mode()==Protocol.ENTRY||packet.mode()==Protocol.ABSENCE)) {
                InetSocketAddress from=new InetSocketAddress(active.getInetAddress(),packet.replyPort>0?packet.replyPort:target.getPort());
                if(!isSelf(packet,from)){Peer latest=upsertPeer(packet,from,false);if(latest!=null){known=latest;discovered=true;}}
            }
        } catch(IOException|RuntimeException ignored) { }
        finally {
            closeSocket(socket);releaseConnection(socket);
            synchronized(gate) {
                if(discovered)probeCooldowns.remove(target);
                else if(!closed){
                    ProbeCooldown cooldown=probeCooldowns.get(target);
                    if(cooldown==null&&probeCooldowns.size()<2000){cooldown=new ProbeCooldown();probeCooldowns.put(target,cooldown);}
                    if(cooldown!=null){cooldown.failures=Math.min(4,cooldown.failures+1);cooldown.next=System.nanoTime()+TimeUnit.SECONDS.toNanos(3L<<(cooldown.failures-1));}
                }
            }
        }
        if(connected&&!discovered&&known!=null&&security!=null&&known.fingerprint!=null&&security.isTrusted(known.deviceId,known.fingerprint)) {
            sessions.scheduleSync(known);
        }
    }

    static boolean idleSyncDue(Peer peer,long now) { return LanSecureSession.idleSyncDue(peer, now); }

    private void syncPeer(Peer peer) { sessions.syncPeer(peer); }

    private void acceptLoop() {
        while (!closed && tcp!=null && !tcp.isClosed()) try {
            Socket client=tcp.accept();
            if(!registerConnection(client,ConnectionClass.CONTROL,false)){client.close();continue;}
            if(!loopback && socketBinding!=null) try { socketBinding.bindAccepted(client); } catch(IOException ignored) { }
            try { controlWorkers.execute(()->dispatchConnection(client)); } catch (RejectedExecutionException e) { releaseConnection(client); client.close(); }
        } catch (IOException e) { if (!closed && tcp!=null && !tcp.isClosed()) listener.error("文件监听失败："+e.getMessage()); }
    }
    private boolean dispatchConnection(Socket client) {
        boolean handedOff=false;
        try {
            if(closed)return false;
            if(!loopback&&socketBinding!=null&&!socketBinding.allows(client.getInetAddress()))return false;
            RequestInput prefix=new RequestInput(client);prefix.begin(5000);
            if(prefix.read()!='F'||prefix.read()!='Q')return false;
            int operation=prefix.read();if(prefix.read()!='\n')return false;
            if(operation=='D')serveDiscovery(client,prefix);
            else if(operation=='2'&&security!=null)handedOff=sessions.serveSecure(client);
            else if(operation=='R'&&security!=null)handedOff=acceptReverse(client,prefix);
        } catch(IOException|RuntimeException ignored) { }
        finally {if(!handedOff){closeSocket(client);releaseConnection(client);}}
        return handedOff;
    }
    private boolean acceptReverse(Socket socket,InputStream input)throws IOException {
        byte[] bytes=new byte[32];new DataInputStream(input).readFully(bytes);String ticket=new String(bytes,java.nio.charset.StandardCharsets.US_ASCII);
        synchronized(gate){ReverseRequest request=reverseRequests.get(ticket);if(request==null||!security.isTrusted(request.deviceId,request.fingerprint))return false;
            closeSocket(request.direct);releaseConnection(request.direct);
            if(!moveConnection(socket,request.kind))return false;
            reverseRequests.remove(ticket);request.client=socket;connectionFingerprints.put(socket,request.fingerprint);closeSocket(request.direct);request.ready.countDown();return true;}
    }
    /** 回连只改变 TCP 建连方向，TLS 配对与共享、远控权限仍走原有检查。 */
    public Socket connectPeer(Peer peer,int targetPort)throws IOException {
        return connectPeer(peer,targetPort,new ConnectCancellation());
    }
    public Socket connectPeer(Peer peer,int targetPort,ConnectCancellation cancellation)throws IOException {
        return connectPeer(peer,targetPort,cancellation,false);
    }
    Socket connectPeer(Peer peer,int targetPort,ConnectCancellation cancellation,boolean control)throws IOException {
        Socket direct=new Socket(Proxy.NO_PROXY);ReverseRequest request=null;String ticket=UUID.randomUUID().toString().replace("-","");
        java.util.concurrent.atomic.AtomicReference<Socket> connecting=new java.util.concurrent.atomic.AtomicReference<>(direct);
        synchronized(gate){
            if(closed||cancellation.isCancelled()){direct.close();throw new IOException("连接已取消");}
            if(!registerConnection(direct,control?ConnectionClass.CONTROL:ConnectionClass.TOOL,true)){direct.close();throw new ConnectionCapacityException();}
            connectionFingerprints.put(direct,peer.fingerprint);
            if(security.isTrusted(peer.deviceId,peer.fingerprint)){
                request=new ReverseRequest();
                request.deviceId=peer.deviceId;
                request.fingerprint=peer.fingerprint;
                request.port=targetPort;
                request.direct=direct;
                request.kind=control?ConnectionClass.CONTROL:ConnectionClass.TOOL;
                reverseRequests.put(ticket,request);
            }
            }
        ScheduledFuture<?> nudge=null;
        ReverseRequest activeRequest=request;
        cancellation.onCancel(()->{
            synchronized(gate) {
                Socket active=connecting.get();closeSocket(active);releaseConnection(active);
                reverseRequests.remove(ticket);
                if(activeRequest!=null) {
                    if(activeRequest.client!=null){closeSocket(activeRequest.client);releaseConnection(activeRequest.client);}
                    activeRequest.ready.countDown();
                }
            }
        });
        try {
            if(cancellation.isCancelled())throw new IOException("连接已取消");
            if(request!=null)nudge=timer.schedule(()->{
                synchronized(gate){
                    if(cancellation.isCancelled()||!reverseRequests.containsKey(ticket))return;
                }
                try{
                    if(!cancellation.isCancelled())probe(peer.endpoint);
                }
                catch(IOException ignored){
                }
            },150,TimeUnit.MILLISECONDS);
            boolean[] attempted={false};
            IOException failure=null;
            try {
                direct=connectSocket(direct,new InetSocketAddress(peer.endpoint.getAddress(),targetPort),connections,s->{
                    attempted[0]=true;
                    synchronized(gate){
                        Socket previous=connecting.getAndSet(s);if(previous!=s)connectionFingerprints.remove(previous);
                        connectionFingerprints.put(s,peer.fingerprint);
                        if(cancellation.isCancelled()){closeSocket(s);releaseConnection(s);throw new UncheckedIOException(new IOException("连接已取消"));}
                        if(activeRequest!=null){activeRequest.direct=s;if(activeRequest.client!=null)closeSocket(s);}
                    }
                },(active,target)->peerConnector.connect(active,target));
            }catch(IOException e){if(!attempted[0])throw e;failure=e;}
            if(cancellation.isCancelled())throw new IOException("连接已取消");
            if(failure==null){synchronized(gate){reverseRequests.remove(ticket);if(request==null||request.client==null){direct.setSoTimeout(45000);return direct;}}}
            direct.close();releaseConnection(direct);
            if(request==null)throw new IOException("无法连接对方",failure);
            try{if(!request.ready.await(8,TimeUnit.SECONDS))throw new IOException("无法连接对方，请确认双方已升级并允许局域网连接",failure);}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("连接已取消",e);}
            synchronized(gate){if(cancellation.isCancelled()||request.client==null||closed||!security.isTrusted(request.deviceId,request.fingerprint))throw new IOException("连接已取消或设备信任已撤销");connectionFingerprints.put(request.client,peer.fingerprint);}
            request.client.setSoTimeout(45000);return request.client;
        }
        catch(IOException|RuntimeException e){
            closeSocket(direct);
            releaseConnection(direct);
            synchronized(gate){
                if(request!=null&&request.client!=null){
                    closeSocket(request.client);
                    releaseConnection(request.client);
                }
            }
            throw e;
        }
        finally{cancellation.detach();if(nudge!=null)nudge.cancel(false);synchronized(gate){reverseRequests.remove(ticket);}}
    }
    public void releaseConnection(Socket socket){synchronized(gate){
        ConnectionClass kind=connectionClasses.remove(socket);
        if(kind==ConnectionClass.CONTROL)controlActive--;else if(kind==ConnectionClass.DATA)dataActive--;else if(kind==ConnectionClass.TOOL)toolActive--;
        outboundControls.remove(socket);connections.remove(socket);connectionFingerprints.remove(socket);probeSockets.remove(socket);
    }}

    void serveReverse(InetSocketAddress endpoint,int servicePort,String ticket,String id,String fingerprint,int epoch) {
        int sharePort=port==65535?65534:port+1,phonePort=port>=65534?port-2:port+2;
        if(servicePort!=port&&servicePort!=sharePort&&servicePort!=phonePort)return;
        Socket socket=new Socket(Proxy.NO_PROXY);
        synchronized(gate){
            if(closed||epoch!=transportEpoch||!security.isTrusted(id,fingerprint)||!registerConnection(socket,servicePort==port?ConnectionClass.CONTROL:ConnectionClass.TOOL,true)){closeSocket(socket);return;}
            connectionFingerprints.put(socket,fingerprint);
        }
        boolean handedOff=false;
        try {
            socket=connectSocket(socket,endpoint,connections,s->{
                synchronized(gate){
                    if(epoch!=transportEpoch||!security.isTrusted(id,fingerprint)){
                        closeSocket(s);
                        throw new UncheckedIOException(new IOException("连接已取消或设备信任已撤销"));
                    }
                }
            },(active,target)->active.connect(target,8000));
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(("FQR\n"+ticket).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            if(servicePort==port)handedOff=dispatchConnection(socket);else security.acceptReverse(servicePort,socket);
        }catch(IOException|RuntimeException ignored){}
        finally{if(!handedOff){closeSocket(socket);releaseConnection(socket);}}
    }
    private void serveDiscovery(Socket client,InputStream input)throws IOException {
        Protocol.Packet packet=Protocol.parse(SecureIdentity.readFrame(input,60000));
        if(packet==null||(packet.mode()!=Protocol.ENTRY&&packet.mode()!=Protocol.ANSWER&&packet.mode()!=Protocol.ABSENCE))return;
        InetSocketAddress from=new InetSocketAddress(client.getInetAddress(),packet.replyPort>0?packet.replyPort:port);
        if(isSelf(packet,from))return;
        Peer peer=upsertPeer(packet,from,false);
        if(peer==null)return;
        if(packet.mode()==Protocol.ENTRY) {
            boolean peerUtf8=(packet.command&(Protocol.UTF8|Protocol.CAP_UTF8))!=0||peer.utf8;
            SecureIdentity.writeFrame(client.getOutputStream(),withPort(encode(Protocol.ANSWER|Protocol.FILE|Protocol.CAP_UTF8|(peerUtf8?Protocol.UTF8:0),
                Protocol.field(nickname),Protocol.field(group))));
        }
    }
    Socket secureConnect(InetSocketAddress endpoint)throws IOException {
        return secureConnect(endpoint,null);
    }
    Socket secureConnect(InetSocketAddress endpoint,java.util.function.Consumer<Socket> beforeConnect)throws IOException {
        return secureConnect(endpoint,beforeConnect,ConnectionClass.CONTROL);
    }
    Socket secureConnect(InetSocketAddress endpoint,java.util.function.Consumer<Socket> beforeConnect,ConnectionClass kind)throws IOException {
        if(loopback&&!endpoint.getAddress().isLoopbackAddress())throw new IOException("测试模式不能访问局域网");
        Socket socket=new Socket(Proxy.NO_PROXY);
        synchronized(gate){
            if(closed){socket.close();throw new IOException("服务已关闭");}
            if(!registerConnection(socket,kind,true)){socket.close();throw new ConnectionCapacityException();}
        }
        try {
            socket=connectSocket(socket,endpoint,connections,beforeConnect,(active,target)->active.connect(target,8000));
            socket.setSoTimeout(5000);socket.getOutputStream().write(new byte[]{'F','Q','2','\n'});return socket;
        } catch(IOException|RuntimeException e){socket.close();releaseConnection(socket);throw e;}
    }

    public void requireSecurePeer(Peer peer)throws IOException { sessions.requireSecurePeer(peer); }
    public void verifyPeer(Peer peer)throws IOException { sessions.verifyPeer(peer); }
    public void verifyPeer(Peer peer,Transfer transfer)throws IOException { sessions.verifyPeer(peer, transfer); }

    private void sendReleaseFiles(Peer peer,String body) throws IOException { releaseQueue.sendReleaseFiles(peer, body); }
    static final class PendingRelease {
        String key,deviceId,fingerprint,body;
        Peer peerHint;
        long createdAt,lastAttempt;
        int attempts;
        boolean done;
        final AtomicBoolean sending=new AtomicBoolean(),transmitting=new AtomicBoolean();
    }
    final Map<String,PendingRelease> pendingReleases=new LinkedHashMap<>();
    static final int[] RELEASE_RETRY_SECONDS={2,4,8,15};

    private Peer releaseTarget(PendingRelease item,boolean allowHint) { return releaseQueue.releaseTarget(item, allowHint); }
    private void queueRelease(Peer peer,String body) { releaseQueue.queueRelease(peer, body); }
    private void retryReleases() { releaseQueue.retryReleases(); }

    public void reject(Peer peer,long packet) throws IOException {reject(peer,packet,null);}
    public void reject(Peer peer,long packet,Integer fileId) throws IOException {
        if(fileId!=null&&fileId<0)throw new IllegalArgumentException("附件编号无效");
        requireSecurePeer(peer);queueRelease(peer,fileId==null?Long.toString(packet):"reject:"+packet+":"+fileId);
    }
    public boolean offering(String peer,long packet,long file) { return offerStore.offering(peer, packet, file); }
    public void revokeOffers() throws IOException { offerStore.revokeOffers(); }
    public boolean isOffered(File file) { return offerStore.isOffered(file); }
    static final Set<String> receivingPaths=new HashSet<>();
    static final Set<File> activePartials=new HashSet<>();
    public static void cleanExpiredPartial(File part,long cutoff)throws IOException { LanFileTransfer.cleanExpiredPartial(part, cutoff); }
    public static void discardPartial(Peer peer,long packet,Protocol.Attachment file,File destination)throws IOException { LanFileTransfer.discardPartial(peer, packet, file, destination); }
    public void receiveFile(Peer peer,long packet,Protocol.Attachment file,File destination,Transfer transfer,Progress progress) throws IOException { fileTransfer.receiveFile(peer, packet, file, destination, transfer, progress); }
    public static File partialFile(Peer peer,long packet,Protocol.Attachment file,File destination) { return LanFileTransfer.partialFile(peer, packet, file, destination); }

    public static long partialLength(Peer peer,long packet,Protocol.Attachment file,File destination)throws IOException { return LanFileTransfer.partialLength(peer, packet, file, destination); }
    public static long availableSpace(File directory) { return LanFileTransfer.availableSpace(directory); }
    public static void requireSpace(File directory,long extra) throws IOException { LanFileTransfer.requireSpace(directory, extra); }
    /** 先终止网络与未确认配对，数据库及任务清理仍可在后台队列完成。 */
    public void stopListening() {
        if(!transportStopped.compareAndSet(false,true))return;
        closed=true;
        if(security!=null)security.cancelConfirmations();
        DatagramSocket receiver=udp;if(receiver!=null)receiver.close();
        ServerSocket listener=tcp;if(listener!=null)try{listener.close();}catch(IOException ignored){ }
        for(Socket socket:connections)closeSocket(socket);
        for(Socket socket:probeSockets)closeSocket(socket);
        try{timer.execute(this::flushOfferCompletions);}catch(RejectedExecutionException ignored){ /* close() 仍会同步保存确认日志。 */ }
    }
    @Override public void close() {
        synchronized(StoredOffers.writer){
            if (cleanupStarted) return;
            cleanupStarted=true;
            flushOfferCompletions();
        synchronized (gate) {
            // 最后保存失败也保留原快照和日志；清空内存后禁止连接 finally 再次写盘。
            offersPersistingClosed=true;
            if(!closed)for (Peer p:peers.values()) try { send(encode(Protocol.EXIT,nickname,null),p.endpoint); } catch (IOException ignored) { }
            stopListening();
            for (Socket socket:connections) try { socket.close(); } catch (IOException ignored) { }
            for (Socket socket:probeSockets) try { socket.close(); } catch (IOException ignored) { }
            for (PendingDownload pd:pendingDownloads) { pd.ready.countDown(); pd.done.countDown(); } pendingDownloads.clear();
            cancelReverseRequests();
            connections.clear();connectionClasses.clear();outboundControls.clear();controlActive=dataActive=toolActive=0;connectionFingerprints.clear(); probeSockets.clear(); pendingTcpTargets.clear(); offers.clear();
            releaseQueue.removeReleases(item->true);
            for (Pending p:pending.values()) { p.message.state="已断开，未确认送达"; listener.message(p.peer,p.message.copy(),true); } pending.clear();
        }}
        timer.shutdownNow(); fileWorkers.shutdownNow();controlWorkers.shutdownNow();messageWorkers.shutdownNow();probeWorkers.shutdownNow();coldProbeWorkers.shutdownNow();idleSyncWorkers.shutdownNow();urgentSyncWorkers.shutdownNow();
        if(security!=null)security.removeRevocationObserver(transportRevoked);
    }
}
