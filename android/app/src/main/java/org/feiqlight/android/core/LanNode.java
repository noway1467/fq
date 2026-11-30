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
        public List<Protocol.Attachment> files=new ArrayList<>();
        // 仅本机发送流程填写，绝不编码进网络报文。
        public List<String> localPaths=new ArrayList<>();
        public Message copy() {
            Message m=new Message(); m.number=number; m.time=time; m.text=text; m.state=state; m.outgoing=outgoing; m.files=new ArrayList<>(files); m.localPaths=new ArrayList<>(localPaths); return m;
        }
    }
    public interface Listener {
        void peersChanged();
        void message(Peer peer, Message message, boolean update);
        void error(String text);
        default void networkStateChanged(boolean available,String reason) { }
        default void networkReset() { }
        default void offerCanceled(Peer peer,long packet) { }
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
    private volatile SocketBinding socketBinding;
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
        private ConnectCancellation connecting;
        private boolean requireTrust;
        public void requireTrustedPeer(){requireTrust=true;}
        public boolean isCancelled() { return cancelled; }
        public boolean isPaused() { return paused; }
        public synchronized void pause() { paused=true;close(); }
        private synchronized void attach(Socket value) throws IOException {
            if (cancelled) { value.close(); throw new IOException("已取消传输"); } socket=value;
        }
        private synchronized void detach(Socket value) {if(socket==value)socket=null;}
        @Override public synchronized void close() { cancelled=true;if(connecting!=null)connecting.close(); if (socket!=null) try { socket.close(); } catch (IOException ignored) { } }
    }
    private static final class Pending {
        final Peer peer;
        final InetSocketAddress endpoint;
        final String login,deviceId,fingerprint;
        final AtomicBoolean sending=new AtomicBoolean();
        final AtomicBoolean transmitting=new AtomicBoolean();
        volatile boolean delivered,directFailed,canceled;
        boolean requireTrust;
        volatile long attemptStarted=System.nanoTime();
        volatile Socket connectingSocket;
        Message message; byte[] bytes; long last; int attempts=1;
        Pending(Peer peer){this.peer=peer;endpoint=peer.endpoint;login=peer.login;deviceId=peer.deviceId;fingerprint=peer.fingerprint;}
    }
    private static final class Offer {
        File file; long size, modified, expires;
        Source source;
        Peer peer; Message message; long packet, id, progressVersion; int percent; String state;
        String deviceId,fingerprint,sha256,storedMessageState,storedOrigin;
        boolean canceled,stored,sourceMissing;
        final Set<Socket> activeSockets=new HashSet<>();
        final Map<Socket,Long> activeStreams=new HashMap<>();
        final AtomicBoolean pushing=new AtomicBoolean();
    }
    private static final class PendingDownload {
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
    private final Object gate=new Object();
    // Android/旧 JDK 的 receive() 持有 socket 自身监视器；发送绝不能争用这把阻塞锁。
    private final Object udpSendGate=new Object();
    private final Map<String,Peer> peers=new LinkedHashMap<>();
    private final Set<InetSocketAddress> remembered=new LinkedHashSet<>();
    private final Map<Long,Pending> pending=new HashMap<>();
    private final Map<String,Long> seen=new LinkedHashMap<>();
    private final Map<String,Offer> offers=new HashMap<>();
    private final List<PendingDownload> pendingDownloads=new ArrayList<>();
    private static final int BATCH_FILE_LIMIT=64,BATCH_FILE_IDLE_MILLISECONDS=1500,BATCH_REQUEST_MILLISECONDS=3000;
    private static final class FileConnection {
        Socket raw;
        SSLSocket tls;
        String deviceId,fingerprint;
        InetSocketAddress endpoint;
        int epoch,files;
        long idleSince;
        ScheduledFuture<?> idleTimeout;
    }
    private FileConnection idleFileConnection;
    private final Map<Socket,String> fileBatchPeers=new HashMap<>();
    private FileConnection createFileConnection(Socket raw,SSLSocket tls,Peer peer) {
        FileConnection channel=new FileConnection();channel.raw=raw;channel.tls=tls;channel.deviceId=peer.deviceId;channel.fingerprint=peer.fingerprint;
        channel.endpoint=new InetSocketAddress(raw.getInetAddress(),raw.getPort());channel.epoch=transportEpoch();
        synchronized(gate){fileBatchPeers.put(raw,peer.deviceId);}return channel;
    }
    private void closeFileConnection(FileConnection channel) {
        if(channel==null)return;
        synchronized(gate) {
            if(idleFileConnection==channel)idleFileConnection=null;
            if(channel.idleTimeout!=null)channel.idleTimeout.cancel(false);
            closeSocket(channel.raw);closeSocket(channel.tls);
            releaseConnection(channel.raw);fileBatchPeers.remove(channel.raw);
        }
    }
    private void closeFileBatches(String deviceId) {
        synchronized(gate) {
            List<Socket> sockets=new ArrayList<>();
            for(Map.Entry<Socket,String> entry:fileBatchPeers.entrySet())if(deviceId==null||deviceId.equals(entry.getValue()))sockets.add(entry.getKey());
            for(Socket socket:sockets)closeSocket(socket);
            if(idleFileConnection!=null&&(deviceId==null||deviceId.equals(idleFileConnection.deviceId)))closeFileConnection(idleFileConnection);
        }
    }
    /** 接收服务在 SAF 导出阶段取消时，网络步骤虽已完成，当前批量连接仍须立即丢弃。 */
    public void discardFileBatch(Peer peer) {
        synchronized(gate){if(idleFileConnection!=null&&peer.deviceId.equals(idleFileConnection.deviceId))closeFileConnection(idleFileConnection);}
    }
    private FileConnection takeFileConnection(Peer peer) {
        synchronized(gate) {
            FileConnection channel=idleFileConnection;
            if(channel==null)return null;
            idleFileConnection=null;
            if(closed||channel.epoch!=transportEpoch||!channel.deviceId.equals(peer.deviceId)||!channel.fingerprint.equals(peer.fingerprint)||
                !channel.endpoint.equals(peer.endpoint)||channel.raw.isClosed()||channel.tls.isClosed()||!security.isTrusted(peer.deviceId,peer.fingerprint)) {
                closeFileConnection(channel);return null;
            }
            channel.idleTimeout.cancel(false);return channel;
        }
    }
    private void returnFileConnection(FileConnection channel,Transfer transfer) {
        synchronized(gate) {
            if(closed||transfer.isCancelled()||channel.files>=BATCH_FILE_LIMIT||channel.epoch!=transportEpoch||channel.raw.isClosed()||channel.tls.isClosed()||
                !security.isTrusted(channel.deviceId,channel.fingerprint)) {closeFileConnection(channel);return;}
            if(idleFileConnection!=null)closeFileConnection(idleFileConnection);
            idleFileConnection=channel;
            channel.idleSince=System.nanoTime();
            channel.idleTimeout=timer.schedule(()->{synchronized(gate){if(idleFileConnection==channel&&System.nanoTime()-channel.idleSince>=
                TimeUnit.MILLISECONDS.toNanos(BATCH_FILE_IDLE_MILLISECONDS))closeFileConnection(channel);}},BATCH_FILE_IDLE_MILLISECONDS,TimeUnit.MILLISECONDS);
        }
    }
    private final Set<String> activeSyncPeers=new HashSet<>();
    private final Set<String> queuedIdleSync=new HashSet<>();
    private final ExecutorService idleSyncWorkers=Executors.newFixedThreadPool(2,r->{Thread worker=new Thread(r,"feiq-idle-sync");worker.setDaemon(true);return worker;});
    private static final class ReverseRequest {
        String deviceId,fingerprint;int port;Socket client,direct;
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
    private final Map<String,ReverseRequest> reverseRequests=new HashMap<>();
    private final Set<String> activeReverseRequests=new HashSet<>();
    private int transportEpoch;
    public int transportEpoch(){synchronized(gate){return transportEpoch;}}
    interface PeerConnector {void connect(Socket socket,InetSocketAddress target)throws IOException;}
    private PeerConnector peerConnector=(socket,target)->socket.connect(target,8000);
    private static void closeSocket(Socket socket){try{socket.close();}catch(IOException ignored){}}
    private Socket connectSocket(Socket socket,InetSocketAddress target,Set<Socket> registered,java.util.function.Consumer<Socket> beforeConnect,PeerConnector connector)throws IOException {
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
                closeSocket(socket);registered.remove(socket);registered.add(retry);
                if(registered==connections&&connections.size()>8){registered.remove(retry);closeSocket(retry);throw new IOException("服务已关闭或连接任务过多",failure);}
            }
            try {
                // 重新登记传输/待发送/回连的 socket，取消操作必须能关闭第二次连接。
                if(beforeConnect!=null)beforeConnect.accept(retry);
                if(closed||retry.isClosed())throw new IOException("连接已取消");
                connector.connect(retry,target);return retry;
            } catch(IOException|RuntimeException retryFailure) {
                closeSocket(retry);synchronized(gate){registered.remove(retry);}
                retryFailure.addSuppressed(failure);throw retryFailure;
            }
        }
    }
    private static boolean isOfferCompleted(Offer offer){return offer!=null&&(offer.stored||StoredOffers.isCompletedState(offer.state));}
    public static boolean isUnconfirmedState(String state){String value=state==null?"":state;return "等待确认".equals(value)||value.contains("未确认")||value.contains("失败");}
    private boolean tryBeginOfferStream(String key,java.util.function.Predicate<Offer> authorize,Socket client,long[] version,Offer[] selected) {
        synchronized(StoredOffers.writer){synchronized(gate){
            Offer offer=offers.get(key);
            if(!closed&&offer!=null&&!offer.canceled&&!offer.sourceMissing&&offer.expires>=System.nanoTime()&&authorize.test(offer)){
                offer.expires=System.nanoTime()+TimeUnit.DAYS.toNanos(7);
                version[0]=++offer.progressVersion;
                offer.activeSockets.add(client);
                offer.activeStreams.put(client,version[0]);
                selected[0]=offer;
                return true;
            }
            version[0]=0;
            selected[0]=null;
            return false;
        }}
    }
    private void endOfferStream(Offer offer,Socket client){if(offer!=null&&client!=null)synchronized(gate){offer.activeSockets.remove(client);offer.activeStreams.remove(client);}}
    private void interruptedOfferStream(Offer offer,Socket client,long version) {
        int percent;
        synchronized(gate) {
            endOfferStream(offer,client);
            if(offer.canceled)return;
            if(!offer.activeStreams.isEmpty()) {
                if(offer.progressVersion==version)offer.progressVersion=Collections.max(offer.activeStreams.values());
                return;
            }
            percent=offer.percent;
        }
        progress(offer,version,percent,"传输中断或保存确认未送达");
    }
    static int storedTimeoutMilliseconds(long size) {
        return (int)(45000+Math.min(555,Math.max(0,size)/(8L*1024*1024))*1000);
    }
    public boolean hasActiveOutgoingTransfer(String peerId,long packet){
        synchronized(gate){
            return offers.values().stream().anyMatch(o->o.peer.id().equals(peerId)&&o.packet==packet&&!o.canceled&&!o.activeSockets.isEmpty());
        }
    }
    public boolean hasActiveOutgoingTransfer(String peerId){synchronized(gate){return offers.values().stream().anyMatch(o->o.peer.id().equals(peerId)&&!o.canceled&&!o.activeSockets.isEmpty());}}
    public boolean canCancelOutgoing(String peerId,long packet){
        synchronized(gate){
            Pending item=pending.get(packet);
            return (item!=null&&!item.canceled&&!item.delivered&&item.peer.id().equals(peerId))||offers.values().stream().anyMatch(o->o.peer.id().equals(peerId)
                &&o.packet==packet&&!o.canceled&&o.expires>=System.nanoTime()&&!isOfferCompleted(o));
        }
    }
    public boolean hasUndeliveredOutgoing(String peerId,long packet,String state){
        synchronized(gate){
            Pending item=pending.get(packet);
            return item!=null&&!item.canceled&&!item.delivered&&item.peer.id().equals(peerId)||isUnconfirmedState(state)
                &&offers.values().stream().anyMatch(o->o.peer.id().equals(peerId)&&o.packet==packet&&!o.canceled&&!isOfferCompleted(o));
        }
    }
    public boolean cancelOutgoing(String peerId,long packet)throws IOException{return cancelOutgoing(peerId,packet,null,true);}
    public boolean cancelOutgoing(String peerId,long packet,String knownState,boolean notify)throws IOException{return cancelOutgoingInternal(peerId,packet,knownState,notify,false);}
    public boolean cancelUndeliveredOutgoing(String peerId,long packet,String state,boolean notify)throws IOException{return cancelOutgoingInternal(peerId,packet,state,notify,true);}
    private boolean cancelOutgoingInternal(String peerId,long packet,String knownState,boolean notify,boolean onlyUndelivered)throws IOException {
        Pending item=null;
        List<Map.Entry<String,Offer>> selected=new ArrayList<>();
        List<Socket> sockets=new ArrayList<>();
        Socket connecting=null;
        Message stateMessage=null;
        Peer notifyPeer=null;
        boolean wasPending=false,updateState=false;
        Peer cancelPeer=null;
        List<Runnable> notices=new ArrayList<>();
        synchronized(StoredOffers.writer){Map<String,Offer> next;String state;
        synchronized(gate){Pending candidate=pending.get(packet);if(candidate!=null&&candidate.peer.id().equals(peerId)&&!candidate.canceled&&!candidate.delivered)item=candidate;
            for(Map.Entry<String,Offer> entry:offers.entrySet()){
                Offer offer=entry.getValue();
                if(offer.peer.id().equals(peerId)&&offer.packet==packet&&!offer.canceled&&!isOfferCompleted(offer))selected.add(entry);
            }
            boolean active=selected.stream().anyMatch(entry->!entry.getValue().activeSockets.isEmpty());
            String actualState=item!=null?item.message.state:selected.stream().map(entry->entry.getValue().message==null
                ?entry.getValue().storedMessageState:entry.getValue().message.state).filter(Objects::nonNull).findFirst().orElse(null);
            state=item!=null?actualState:"已送达".equals(actualState)?actualState:(knownState!=null&&!knownState.isEmpty()?knownState:actualState);
            if(onlyUndelivered&&"已送达".equals(knownState))return false;if(onlyUndelivered&&item==null&&(!isUnconfirmedState(state)||active))return false;if(item==null&&selected.isEmpty())return false;
            if(notify&&!onlyUndelivered&&!selected.isEmpty()&&(active||"已送达".equals(state)||selected.stream().anyMatch(entry->entry.getValue().percent>0)
                ||item!=null&&(item.transmitting.get()||item.attempts>0)||isUnconfirmedState(state))) {
                Peer target=item!=null?item.peer:selected.get(0).getValue().peer;
                Offer grant=selected.get(0).getValue();
                cancelPeer=new Peer(target.endpoint,target.login,target.host,target.name,target.group);
                cancelPeer.deviceId=grant.deviceId;
                cancelPeer.fingerprint=grant.fingerprint;
                if(!Objects.equals(target.deviceId,grant.deviceId)||!Objects.equals(target.fingerprint,grant.fingerprint))cancelPeer.endpoint=null;
                cancelPeer.conversationId=target.id();
            }
            next=new HashMap<>(offers);
            for(Map.Entry<String,Offer> entry:selected)next.remove(entry.getKey());
        }if(!selected.isEmpty())saveOffers(next);
        synchronized(gate){
            if(item!=null){item.canceled=true;pending.remove(packet);connecting=item.connectingSocket;item.connectingSocket=null;stateMessage=item.message;wasPending=true;}
            for(Map.Entry<String,Offer> entry:selected){
                Offer offer=entry.getValue();
                offer.canceled=true;
                offers.remove(entry.getKey());
                sockets.addAll(offer.activeSockets);
                offer.activeSockets.clear();
                offer.progressVersion++;
                offer.state="已取消发送";
                int percent=offer.percent;if(notify)notices.add(()->listener.fileProgress(offer.peer,offer.packet,offer.id,percent,"已取消发送",0));
                if(stateMessage==null&&offer.message!=null)stateMessage=offer.message;
                if(notifyPeer==null)notifyPeer=offer.peer;
            }
            updateState=wasPending||isUnconfirmedState(state)&&!"已送达".equals(state);if(updateState&&stateMessage!=null)stateMessage.state="已取消发送";
        }}
        if(connecting!=null)closeSocket(connecting);
        for(Socket socket:sockets)closeSocket(socket);
        if(!closed)for(Runnable notice:notices)notice.run();
        if(notify&&updateState&&stateMessage!=null)listener.message(item!=null?item.peer:notifyPeer,stateMessage.copy(),true);
        if(cancelPeer!=null) {
            queueRelease(cancelPeer,"cancel:"+packet);
        }
        return true;
    }
    public void cancelUndeliveredOutgoingForPeer(String peerId)throws IOException { cancelUndeliveredOutgoingForPeer(peerId,Collections.emptyList()); }
    public void cancelUndeliveredOutgoingForPeer(String peerId,Collection<Long> unconfirmedPackets)throws IOException {
        List<Map.Entry<Long,String>> messages;
        synchronized(gate){
            Map<Long,String> unique=new LinkedHashMap<>();
            for(Pending item:pending.values())if(item.peer.id().equals(peerId)&&!item.canceled&&!item.delivered)unique.put(item.message.number,item.message.state);
            for(Offer offer:offers.values()){
                String state=offer.message==null?offer.storedMessageState:offer.message.state;
                if(offer.peer.id().equals(peerId)&&!offer.canceled&&isUnconfirmedState(state))unique.putIfAbsent(offer.packet,state);
            }
            if(unconfirmedPackets!=null)for(Long packet:unconfirmedPackets)if(packet!=null)unique.putIfAbsent(packet,"未确认送达");
            messages=new ArrayList<>(unique.entrySet());
        }
        for(Map.Entry<Long,String> entry:messages)cancelUndeliveredOutgoing(peerId,entry.getKey(),entry.getValue(),false);
    }
    private void cancelReverseRequests(){closeFileBatches(null);transportEpoch++;for(ReverseRequest request:reverseRequests.values())request.ready.countDown();reverseRequests.clear();}
    // 停止网络不能等待 gate 内尚未返回的系统绑定，连接集合支持独立关闭。
    private final Set<Socket> connections=ConcurrentHashMap.newKeySet();
    private final Map<Socket,String> connectionFingerprints=new ConcurrentHashMap<>();
    private final Set<Socket> probeSockets=ConcurrentHashMap.newKeySet();
    private final java.util.function.Consumer<String> transportRevoked=this::transportRevoked;
    private void transportRevoked(String fingerprint) {
        Set<Socket> closing=new HashSet<>();List<Runnable> notices=new ArrayList<>();List<CountDownLatch> signals=new ArrayList<>();
        synchronized(StoredOffers.writer){boolean removed=false;
        synchronized(gate){
            removeReleases(item->fingerprint.equals(item.fingerprint));
            for(Map.Entry<Socket,String> entry:connectionFingerprints.entrySet())if(fingerprint.equals(entry.getValue())) {
                closing.add(entry.getKey());connections.remove(entry.getKey());probeSockets.remove(entry.getKey());connectionFingerprints.remove(entry.getKey());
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
            if(idleFileConnection!=null&&fingerprint.equals(idleFileConnection.fingerprint)) {
                FileConnection idle=idleFileConnection;idleFileConnection=null;if(idle.idleTimeout!=null)idle.idleTimeout.cancel(false);
                closing.add(idle.raw);closing.add(idle.tls);fileBatchPeers.remove(idle.raw);releaseConnection(idle.raw);
            }
            Iterator<ReverseRequest> requests=reverseRequests.values().iterator();
            while(requests.hasNext()) {
                ReverseRequest request=requests.next();if(!fingerprint.equals(request.fingerprint))continue;
                closing.add(request.direct);connections.remove(request.direct);
                if(request.client!=null){closing.add(request.client);connections.remove(request.client);}
                signals.add(request.ready);requests.remove();
            }
        }
        for(Socket socket:closing)closeSocket(socket);for(CountDownLatch signal:signals)signal.countDown();
        if(removed)try{saveOffers();}catch(IOException error){listener.error("信任已撤销，邀请快照清理失败："+error.getMessage());}
        }
        if(!closed)for(Runnable notice:notices)notice.run();
    }
    private final Set<InetSocketAddress> pendingTcpTargets=new LinkedHashSet<>();
    private final Set<InetSocketAddress> activeTcpProbes=new HashSet<>();
    private final AtomicBoolean tcpFallbackScheduled=new AtomicBoolean();
    private final AtomicLong sequence=new AtomicLong(new SecureRandom().nextInt(0x3fffffff));
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService fileWorkers=Executors.newFixedThreadPool(8);
    private final ExecutorService probeWorkers=Executors.newFixedThreadPool(4,r->{Thread t=new Thread(r,"feiq-probe");t.setDaemon(true);return t;});
    private final Listener listener;
    private final boolean loopback;
    private final int port;
    private final String login, host;
    private String deviceId;
    private SecureIdentity security;
    public interface Source {
        String key();String name();long size();long modified();InputStream open(long offset)throws IOException;
    }
    public interface SourceResolver { Source resolve(String key)throws IOException; }
    private SourceResolver sourceResolver;
    public void setSourceResolver(SourceResolver resolver){if(started)throw new IllegalStateException("需在启动前设置文件来源");sourceResolver=resolver;}
    private String hashSource(Source source)throws IOException {
        try(InputStream input=source.open(0)){
            java.security.MessageDigest hash=java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer=new byte[65536];
            int count;
            while((count=input.read(buffer))>=0)hash.update(buffer,0,count);
            StringBuilder result=new StringBuilder();
            for(byte b:hash.digest())result.append(String.format(Locale.ROOT,"%02x",b&255));
            return result.toString();
        }
        catch(java.security.NoSuchAlgorithmException e){
            throw new IllegalStateException(e);
        }
    }
    private File dataRoot;
    private static final int COMPLETED_OFFER_FLUSH_COUNT=32,COMPLETED_OFFER_FLUSH_DELAY=250;
    private int unflushedOfferCompletions;
    private ScheduledFuture<?> offerFlush;
    public static final int MIN_FILE_LIMIT=100,MAX_FILE_LIMIT=50000;
    private volatile int pendingFileLimit=10000;
    public void setPendingFileLimit(int value){pendingFileLimit=value>=MIN_FILE_LIMIT&&value<=MAX_FILE_LIMIT?value:10000;}
    public void awaitSendSlot(Transfer task)throws IOException {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        while(true){
            if(task.isCancelled())throw new IOException("已取消传输");
            synchronized(gate){if(closed||udp==null)throw new IOException("连接已断开，已发邀请保留");if(pending.size()<64)return;}
            if(System.nanoTime()>=until)throw new IOException("等待对方确认超时，已发邀请保留，请检查连接后继续");
            try{Thread.sleep(25);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("发送等待已中断",e);}
        }
    }
    public void checkOfferCapacity(int count)throws IOException {
        if(count==0)return;
        synchronized(StoredOffers.writer){Set<String> trim;Map<String,Offer> next;
            synchronized(gate){trim=capacityRemovals(count,Collections.emptySet());if(trim.isEmpty())return;next=new HashMap<>(offers);next.keySet().removeAll(trim);}
            saveOffers(next);synchronized(gate){offers.keySet().removeAll(trim);}
        }
    }
    private Set<String> capacityRemovals(int count,Set<String> replaced)throws IOException {
            long now=System.nanoTime();
            Set<String> trim=new HashSet<>();
            List<Map.Entry<String,Offer>> completed=new ArrayList<>();
            for(Map.Entry<String,Offer> entry:offers.entrySet()){Offer offer=entry.getValue();if(!offer.activeSockets.isEmpty())continue;
                if(offer.expires<now)trim.add(entry.getKey());else if(isOfferCompleted(offer))completed.add(entry);}
            completed.sort((a,b)->Long.compare(b.getValue().expires,a.getValue().expires));
            for(int index=StoredOffers.COMPLETED_OFFER_CACHE;index<completed.size();index++)trim.add(completed.get(index).getKey());
            long waiting=offers.entrySet().stream().filter(entry->!trim.contains(entry.getKey())&&!replaced.contains(entry.getKey())&&!isOfferCompleted(entry.getValue())).count();
            if(waiting+count>pendingFileLimit)throw new IOException("待处理文件已达设置上限 "+pendingFileLimit+"，请处理已有任务或在设置中调大");
            return trim;
    }
    public SecureIdentity security(){return security;}
    public void configureSecurity(File root,SecureIdentity.Confirmation confirmation)throws IOException{configureSecurity(root,new SecureIdentity(root),confirmation);}
    public void configureSecurity(File root,SecureIdentity identity,SecureIdentity.Confirmation confirmation)throws IOException{
        if(started)throw new IllegalStateException("安全身份必须在启动前配置");
        dataRoot=root;
        security=identity;
        security.confirmation=confirmation;
        security.observeRevocation(transportRevoked);
        synchronized(StoredOffers.writer){restoreOffers();}
    }
    public String forgetSecurity(Peer peer)throws IOException{
        return security.forget(peer.deviceId);
    }
    private boolean offersPersistingClosed,completionJournalCleanupPending,deliveryDirty;
    private void scheduleDeliverySnapshot() {
        synchronized(StoredOffers.writer){if(closed||offersPersistingClosed||deliveryDirty)return;deliveryDirty=true;
            if(offerFlush==null)offerFlush=timer.schedule(this::flushOfferCompletions,COMPLETED_OFFER_FLUSH_DELAY,TimeUnit.MILLISECONDS);
        }
    }
    private void flushOfferCompletions() {
        synchronized(StoredOffers.writer) {
            if(offersPersistingClosed||unflushedOfferCompletions==0&&!completionJournalCleanupPending&&!deliveryDirty)return;
            try{saveOffers();}catch(IOException error){listener.error("文件完成快照保存失败，确认日志已保留："+error.getMessage());}
        }
    }
    private void storeOfferCompletion(Offer offer)throws IOException {
        synchronized(StoredOffers.writer) {
            synchronized(gate){if(closed||offer.canceled||offers.get(offer.packet+":"+offer.id)!=offer||!security.isTrusted(offer.deviceId,offer.fingerprint))throw new IOException("文件授权已结束，保存确认未提交");}
            if(!offer.stored) {
                if(new File(dataRoot,"transfer-offer-completions.log").length()+256>StoredOffers.COMPLETION_JOURNAL_LIMIT)saveOffers();
                StoredOffers.appendCompletion(dataRoot,offer.packet,(int)offer.id,offer.sha256,
                    System.currentTimeMillis()+TimeUnit.NANOSECONDS.toMillis(offer.expires-System.nanoTime()),offer.deviceId,offer.fingerprint);
                synchronized(gate){offer.stored=true;}unflushedOfferCompletions++;
                if(unflushedOfferCompletions==1&&offerFlush==null)offerFlush=timer.schedule(this::flushOfferCompletions,COMPLETED_OFFER_FLUSH_DELAY,TimeUnit.MILLISECONDS);
            }
            boolean allCompleted;long completedVersion;
            synchronized(gate){offer.percent=100;offer.state="对方已校验保存";completedVersion=++offer.progressVersion;allCompleted=offers.values().stream().allMatch(LanNode::isOfferCompleted);}
            progress(offer,completedVersion,100,"对方已校验保存");
            if(unflushedOfferCompletions>=COMPLETED_OFFER_FLUSH_COUNT||allCompleted)flushOfferCompletions();
        }
    }
    private void saveOffers()throws IOException {saveOffers(offers);}
    private static final class SnapshotRow {
        final long packet,size,modified,expires;final int id,percent;
        final String origin,device,fingerprint,sha,address,login,host,name,group,peer,state,messageState;
        SnapshotRow(Offer offer,long wall,long monotonic) {
            packet=offer.packet;id=(int)offer.id;origin=offer.storedOrigin;size=offer.size;modified=offer.modified;
            expires=wall+TimeUnit.NANOSECONDS.toMillis(offer.expires-monotonic);device=offer.deviceId;fingerprint=offer.fingerprint;sha=offer.sha256;
            InetSocketAddress endpoint=offer.peer.endpoint;address=endpoint.getAddress().getHostAddress()+":"+endpoint.getPort();login=offer.peer.login;
            host=offer.peer.host;name=offer.peer.name;group=offer.peer.group;peer=offer.peer.id();
            state=offer.stored?"对方已校验保存":offer.state;percent=offer.stored?100:offer.percent;messageState=offer.message==null?offer.storedMessageState:offer.message.state;
        }
    }
    private void saveOffers(Map<String,Offer> snapshot)throws IOException {
        if(dataRoot==null)return;
        synchronized(StoredOffers.writer){long coveredLength=new File(dataRoot,"transfer-offer-completions.log").length();
        if(offersPersistingClosed)return;
        List<SnapshotRow> rows;long wall=System.currentTimeMillis(),monotonic=System.nanoTime();
        synchronized(gate){rows=new ArrayList<>(snapshot.size());for(Offer offer:snapshot.values())rows.add(new SnapshotRow(offer,wall,monotonic));}
        ByteArrayOutputStream buffer=new ByteArrayOutputStream();try(DataOutputStream out=new DataOutputStream(buffer)) {
            out.writeInt(2);out.writeInt(rows.size());
            for(SnapshotRow row:rows){
                out.writeLong(row.packet);out.writeInt(row.id);out.writeUTF(row.origin);out.writeLong(row.size);out.writeLong(row.modified);out.writeLong(row.expires);
                out.writeUTF(row.device);out.writeUTF(row.fingerprint);out.writeUTF(row.sha);out.writeUTF(row.address);out.writeUTF(row.login);
                out.writeUTF(row.host);out.writeUTF(row.name);out.writeUTF(row.group);out.writeUTF(row.peer);
            }
            out.writeInt(StoredOffers.OFFER_STATES_MARKER);out.writeInt(rows.size());
            for(SnapshotRow row:rows){
                out.writeLong(row.packet);out.writeInt(row.id);out.writeUTF(row.state==null?"":row.state);out.writeInt(row.percent);
                out.writeUTF(row.messageState==null?"":row.messageState);
            }
        }if(buffer.size()>64*1024*1024)throw new IOException("文件邀请记录过大，请先处理待发送文件");
            IOException cleanupError=StoredOffers.write(new File(dataRoot,"transfer-offers.dat"),buffer.toByteArray(),coveredLength);
            completionJournalCleanupPending=cleanupError!=null;
            deliveryDirty=false;
            unflushedOfferCompletions=0;if(offerFlush!=null){offerFlush.cancel(false);offerFlush=null;}
            if(cleanupError!=null)listener.error("文件快照已保存，确认日志待下次清理："+cleanupError.getMessage());
        }
    }
    public static void cancelStoredOffers(File root,String peerId,Collection<Long> packets)throws IOException {
        StoredOffers.cancel(root,peerId,packets);
    }
    public void restoreOutgoingStates(Map<String,String> states)throws IOException {
        boolean restored=false;
        synchronized(StoredOffers.writer){synchronized(gate){
            for(Offer offer:offers.values()){
                String state=states.get(offer.peer.id()+"/"+offer.packet+"/"+offer.id+"/true");
                if((offer.state==null||offer.state.isEmpty())&&state!=null){
                    offer.state=state;
                    if(StoredOffers.isCompletedState(state))offer.percent=100;
                    offer.stored="对方已校验保存".equals(state);
                    restored=true;
                }
            }
            }if(restored)saveOffers();
        }
    }
    public void replayCompletedOutgoingStates() {
        List<Offer> saved=new ArrayList<>();synchronized(gate){for(Offer offer:offers.values())if(offer.stored)saved.add(offer);}
        for(Offer offer:saved)listener.fileProgress(offer.peer,offer.packet,offer.id,100,"对方已校验保存",0);
    }
    private void restoreOffers()throws IOException {
        byte[] bytes=StoredOffers.read(new File(dataRoot,"transfer-offers.dat"));
        if(bytes==null)return;
        Map<String,StoredOffers.Completion> completed=StoredOffers.readCompletions(dataRoot);
        try(DataInputStream in=new DataInputStream(new ByteArrayInputStream(bytes))){
            int format=in.readInt();
            if(format!=1&&format!=2)throw new IOException("文件任务版本不支持");
            int count=in.readInt();
            if(count<0||count>StoredOffers.MAX_STORED_OFFERS)throw new IOException("文件任务数量无效");
            for(int i=0;i<count;i++){
                Offer o=new Offer();
                o.packet=in.readLong();
                o.id=in.readInt();
                String origin=in.readUTF();o.storedOrigin=origin;
                o.size=in.readLong();
                o.modified=in.readLong();
                long until=in.readLong();
                o.deviceId=in.readUTF();
                o.fingerprint=in.readUTF();
                o.sha256=in.readUTF();
                StoredOffers.Completion completion=completed.get(o.packet+":"+o.id);
                if(completion!=null&&o.sha256.equals(completion.sha256)&&o.deviceId.equals(completion.deviceId)&&o.fingerprint.equals(completion.fingerprint))until=Math.max(until,completion.expires);
                o.peer=new Peer(endpoint(in.readUTF()),in.readUTF(),in.readUTF(),in.readUTF(),in.readUTF());
                o.peer.conversationId=in.readUTF();
                o.peer.deviceId=o.deviceId;
                o.peer.fingerprint=o.fingerprint;
                if(until<=System.currentTimeMillis()||!security.isTrusted(o.deviceId,o.fingerprint)||!SecureIdentity.validFingerprint(o.sha256))continue;
                if(format==1||!origin.startsWith("uri:"))o.file=new File(origin);
                o.expires=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.min(TimeUnit.DAYS.toMillis(7),until-System.currentTimeMillis()));
                offers.put(o.packet+":"+o.id,o);
                sequence.accumulateAndGet(o.packet,Math::max);
            }
            Map<String,StoredOfferState> states=StoredOffers.readOfferStates(in);
            for(Map.Entry<String,StoredOfferState> entry:states.entrySet()){
                Offer offer=offers.get(entry.getKey());
                if(offer!=null){
                    StoredOfferState state=entry.getValue();
                    offer.state=state.state;
                    offer.percent=state.percent;
                    offer.stored="对方已校验保存".equals(state.state);
                    offer.storedMessageState=state.messageState;
                }
            }
        }
        for(Map.Entry<String,StoredOffers.Completion> entry:completed.entrySet()) {
            Offer offer=offers.get(entry.getKey());StoredOffers.Completion completion=entry.getValue();
            if(offer==null||!offer.sha256.equals(completion.sha256)||!offer.deviceId.equals(completion.deviceId)||!offer.fingerprint.equals(completion.fingerprint))continue;
            offer.stored=true;offer.state="对方已校验保存";offer.percent=100;
            long remaining=Math.min(TimeUnit.DAYS.toMillis(7),completion.expires-System.currentTimeMillis());
            if(remaining>0)offer.expires=Math.max(offer.expires,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(remaining));
        }
        Iterator<Offer> restored=offers.values().iterator();
        while(restored.hasNext()) {
            Offer offer=restored.next();
            try {
                if(offer.file==null){if(sourceResolver==null)throw new IOException("文件来源不可用");offer.source=sourceResolver.resolve(offer.storedOrigin.substring(4));}
                offer.sourceMissing=!sourceUnchanged(offer);
            } catch(IOException|SecurityException error){offer.sourceMissing=true;}
            if(offer.sourceMissing&&!offer.stored){restored.remove();listener.fileProgress(offer.peer,offer.packet,offer.id,0,"文件已删除或不可用",0);}
        }
        if(new File(dataRoot,"transfer-offer-completions.log").length()>0)saveOffers();
    }
    private volatile String avatar="default";
    public void setAvatar(String value) {String normalized=Protocol.normalizeAvatar(value);if(normalized==null)throw new IllegalArgumentException("头像数据无效");avatar=normalized;}
    public void setDeviceId(String value) {
        if(started)throw new IllegalStateException("需在启动前设置身份");
        deviceId=Protocol.normalizeDeviceId(value);
    }
    public void rememberPeers(Collection<Peer> saved) {
        synchronized(gate) { for(Peer peer:saved) if(peers.size()<1000 && (!loopback || peer.endpoint.getAddress().isLoopbackAddress())) { peer.conversationId=peer.id();peers.put(peer.id(),peer); } }
    }
    public volatile String nickname, group;
    private volatile DatagramSocket udp;
    private volatile ServerSocket tcp;
    private volatile boolean closed,started,networkAvailable;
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
                for(Socket socket:connections)try{socket.close();}catch(IOException ignored){ }
                for(Socket socket:probeSockets)try{socket.close();}catch(IOException ignored){ }
                for(PendingDownload pd:pendingDownloads){pd.ready.countDown();pd.done.countDown();}pendingDownloads.clear();
                cancelReverseRequests();
                pendingTcpTargets.clear();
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
    private byte[] encode(int command,String body,String extra) {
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
    private void send(byte[] bytes,InetSocketAddress to) throws IOException {
        if (!(to.getAddress() instanceof Inet4Address) || (loopback && !to.getAddress().isLoopbackAddress())) throw new IOException("无效的目标地址");
        synchronized(udpSendGate) {
            if(closed || udp==null)throw new IOException(networkStatus);
            if(!loopback && socketBinding!=null && !socketBinding.allows(to.getAddress()))throw new IOException("目标不在当前局域网内，请重新发现设备");
            byte[] wire=withPort(bytes);
            if(!loopback&&socketBinding!=null)socketBinding.send(udp,wire,to);else udp.send(new DatagramPacket(wire,wire.length,to));
        }
    }
    private boolean routeAllowed(InetAddress address) {
        if(!(address instanceof Inet4Address))return false;
        if(loopback)return address.isLoopbackAddress();
        if(socketBinding==null)return true;
        try{return socketBinding.allows(address);}catch(IOException e){return false;}
    }
    public void probe(InetSocketAddress to) throws IOException {
        probe(to,false);
    }
    private void probe(InetSocketAddress to,boolean broadcast) throws IOException {
        IOException udpFailure=null;
        try {
            send(encode(Protocol.ENTRY|Protocol.CAP_UTF8|Protocol.FILE,Protocol.field(nickname),Protocol.field(group)),to);
        } catch(IOException error) {udpFailure=error;}
        if(!broadcast && started && heartbeatRetry>=TimeUnit.SECONDS.toNanos(1) && routeAllowed(to.getAddress())) {
            synchronized(gate) {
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
        revalidate();fastRefreshUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);refreshNow();
    }
    private synchronized void refreshNow() throws IOException {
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
            try {probe(target);} catch(IOException ignored) { }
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
            synchronized(gate) {if(source==udp)handle(packet,new InetSocketAddress(datagram.getAddress(),datagram.getPort()));}
        } catch (IOException e) { if (!closed && source==udp) { networkChanged(); try { Thread.sleep(100); } catch (InterruptedException stop) { return; } } }
          catch (RuntimeException e) { if (!closed) listener.error("消息处理失败："+e.getMessage()); }
    }
    private Peer upsertPeer(Protocol.Packet p,InetSocketAddress from,boolean authenticated) {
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
                scheduleSync(peer,existing!=null&&!existing.endpoint.equals(from));return peer;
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
    private void handle(Protocol.Packet p,InetSocketAddress from) throws IOException {
        handle(p,p.replyPort>0?new InetSocketAddress(from.getAddress(),p.replyPort):from,false);
    }
    private void handle(Protocol.Packet p,InetSocketAddress from,boolean secure) throws IOException {
        if(secure&&p.mode()==Protocol.RELEASE&&p.body.startsWith("cancel:")) {
            long packet;
            try {String value=p.body.substring(7);if(value.isEmpty()||!value.chars().allMatch(c->c>='0'&&c<='9'))return;packet=Long.parseLong(value);if(packet<=0)return;}
            catch(NumberFormatException ignored){return;}
            Peer sender=null;
            synchronized(gate) {
                if(closed||!security.isTrusted(p.deviceId,p.fingerprint))return;
                for(Peer peer:peers.values())if(Objects.equals(peer.deviceId,p.deviceId)&&Objects.equals(peer.fingerprint,p.fingerprint)){sender=peer;break;}
            }
            if(sender!=null)listener.offerCanceled(sender,packet);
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
                long packet;
                try {packet=Long.parseLong(p.body);}catch(NumberFormatException ignored){return;}
                List<Map.Entry<String,Offer>> refused=new ArrayList<>();
                Map<String,Offer> remaining;
                synchronized(gate){
                for(Map.Entry<String,Offer> entry:offers.entrySet()) {
                    Offer offer=entry.getValue();
                    if(offer.packet==packet&&Objects.equals(offer.deviceId,p.deviceId)&&Objects.equals(offer.fingerprint,p.fingerprint)&&!isOfferCompleted(offer))refused.add(entry);
                }
                if(refused.isEmpty())return;
                remaining=new HashMap<>(offers);
                for(Map.Entry<String,Offer> entry:refused)remaining.remove(entry.getKey());}
                saveOffers(remaining);
                for(Map.Entry<String,Offer> entry:refused) {
                    Offer offer=entry.getValue();List<Socket> sockets;long version;int percent;
                    synchronized(gate){offers.remove(entry.getKey());offer.canceled=true;version=++offer.progressVersion;percent=offer.percent;
                        sockets=new ArrayList<>(offer.activeSockets);offer.activeSockets.clear();offer.activeStreams.clear();}
                    for(Socket socket:sockets)closeSocket(socket);progress(offer,version,percent,"对方已拒绝");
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
            if ((p.command&Protocol.FILE)!=0) m.files=Protocol.parseFiles(p.extra);
            listener.message(peer,m,false);
        }
    }
    public Message sendMessage(Peer peer,String text,List<File> paths) throws IOException {
        return sendMessage(peer,text,paths,null);
    }
    public Message sendFiles(Peer peer,List<File> paths,Map<String,String> relatives)throws IOException{return sendMessage(peer,"",paths,null,relatives);}
    public Message sendSources(Peer peer,List<Source> sources)throws IOException {
        int epoch;Pending item;synchronized(gate){epoch=transportEpoch;item=new Pending(peer);item.requireTrust=isPeerTrusted(peer);}
        requireSecurePeer(item.deviceId,item.fingerprint);
        if(sources.isEmpty()||sources.size()>Protocol.MAX_ATTACHMENTS_PER_MESSAGE)throw new IOException("每批请选择 1–20 个文件");
        Message m=new Message();
        m.number=sequence.incrementAndGet();
        m.time=System.currentTimeMillis();
        m.outgoing=true;
        m.text="";
        m.state="等待确认";
        Map<String,Offer> additions=new HashMap<>();
        for(Source source:sources){
            if(!Protocol.safeName(source.name())||source.size()<0)throw new IOException("文件元数据无效");
            int id=m.files.size();
            String hash=hashSource(source);
            Protocol.Attachment file=new Protocol.Attachment(id,source.name(),source.size(),source.modified()/1000);
            file.sha256=hash;
            m.files.add(file);
            m.localPaths.add("uri:"+source.key());
            Offer o=new Offer();
            o.source=source;
            o.storedOrigin="uri:"+source.key();
            o.size=source.size();
            o.modified=source.modified();
            o.expires=System.nanoTime()+TimeUnit.DAYS.toNanos(7);
            o.peer=peer;
            o.message=m;
            o.packet=m.number;
            o.id=id;
            o.deviceId=item.deviceId;
            o.fingerprint=item.fingerprint;
            o.sha256=hash;
            additions.put(m.number+":"+id,o);
        }
        item.message=m;
        item.bytes=Protocol.encode(m.number,login,host,Protocol.MESSAGE|Protocol.CHECK|Protocol.UTF8|Protocol.FILE,"",Protocol.files(m.files),deviceId,null,
            security.fingerprint);
        item.last=System.nanoTime();
        return publishMessage(item,additions,false,epoch);
    }
    private boolean sourceUnchanged(Offer o)throws IOException {
        if(o.source==null)return o.file.isFile()&&o.file.length()==o.size&&o.file.lastModified()==o.modified;
        Source current=sourceResolver==null?o.source:sourceResolver.resolve(o.source.key());
        return current.size()==o.size&&current.modified()==o.modified;
    }
    public Message retryMessage(Peer peer,Message original) throws IOException {
        return retryMessage(peer,original,transportEpoch(),false);
    }
    public boolean isPeerTrusted(Peer peer) { return security!=null&&security.isTrusted(peer.deviceId,peer.fingerprint); }
    public int pendingMessageCount() { synchronized(gate){return pending.size();} }
    public Message retryMessage(Peer peer,Message original,int epoch,boolean requireTrust) throws IOException {
        return retryMessage(peer,original,epoch,requireTrust,()->!requireTrust||peer.online);
    }
    public Message retryMessage(Peer peer,Message original,int epoch,boolean requireTrust,java.util.function.BooleanSupplier valid) throws IOException {
        Pending item;
        synchronized(gate) {
            if(!original.outgoing || !(original.state.contains("未确认") || original.state.equals("发送失败")) || pending.containsKey(original.number))throw new IOException("此消息正在发送或已送达");
            item=new Pending(peer);item.requireTrust=requireTrust;
        }
        requireSecurePeer(item.deviceId,item.fingerprint);
        Message m=original.copy();m.state="等待确认";
        Map<String,Offer> additions=new HashMap<>();
        if(m.localPaths.size()!=m.files.size())throw new IOException("原文件不可访问或已改变，请重新选择原文件发送");
        for(int index=0;index<m.files.size();index++) {
            Protocol.Attachment attachment=m.files.get(index);
            synchronized(gate){Offer existing=offers.get(m.number+":"+attachment.id);
                if(isOfferCompleted(existing)&&item.deviceId.equals(existing.deviceId)&&item.fingerprint.equals(existing.fingerprint)&&Objects.equals(attachment.sha256,existing.sha256))continue;}
            String origin=m.localPaths.get(index);Offer offer=new Offer();String hash;
            try {
                if(origin.startsWith("uri:")) {
                    if(sourceResolver==null)throw new IOException("文件来源不可用");
                    offer.source=sourceResolver.resolve(origin.substring(4));
                    offer.size=offer.source.size();offer.modified=offer.source.modified();hash=hashSource(offer.source);
                } else {
                    offer.file=new File(origin);
                    if(!offer.file.isFile())throw new IOException("文件不存在");
                    offer.size=offer.file.length();offer.modified=offer.file.lastModified();hash=SecureIdentity.hashFile(offer.file);
                }
                if(offer.size!=attachment.size || !SecureIdentity.validFingerprint(attachment.sha256) || !hash.equals(attachment.sha256) || !sourceUnchanged(offer))throw new IOException("文件已改变");
            } catch(IOException|SecurityException e) { throw new IOException("原文件不可访问或已改变，请重新选择原文件发送",e); }
            offer.storedOrigin=origin;offer.expires=System.nanoTime()+TimeUnit.DAYS.toNanos(7);
            offer.peer=peer;offer.message=m;offer.packet=m.number;offer.id=attachment.id;
            offer.deviceId=item.deviceId;offer.fingerprint=item.fingerprint;offer.sha256=hash;
            additions.put(m.number+":"+attachment.id,offer);
        }
        item.message=m;
        item.bytes=Protocol.encode(m.number,login,host,Protocol.MESSAGE|Protocol.CHECK|Protocol.UTF8|(m.files.isEmpty()?0:Protocol.FILE),
            m.text,m.files.isEmpty()?null:Protocol.files(m.files),deviceId,null,security.fingerprint);
        item.last=System.nanoTime();
        return publishMessage(item,additions,true,epoch,valid);
    }
    private Message sendMessage(Peer peer,String text,List<File> paths,Message original) throws IOException {
        return sendMessage(peer,text,paths,original,Collections.emptyMap());
    }
    private Message sendMessage(Peer peer,String text,List<File> paths,Message original,Map<String,String> relatives) throws IOException {
        if (text==null) text="";
        if (text.indexOf('\0')>=0 || (text.trim().isEmpty() && paths.isEmpty())) throw new IOException("请输入消息或选择文件");
        if (paths.size()>Protocol.MAX_ATTACHMENTS_PER_MESSAGE) throw new IOException("每次最多发送 20 个文件");
        Pending item;
        // 发现报文可以更新联系人，但已发内容与授权必须固定在本次发送的接收地址。
        int epoch;synchronized(gate){epoch=transportEpoch;item=new Pending(peer);item.requireTrust=isPeerTrusted(peer);}
        requireSecurePeer(item.deviceId,item.fingerprint);
        Message m=new Message(); m.number=sequence.incrementAndGet(); m.time=System.currentTimeMillis(); m.text=text; m.state="等待确认"; m.outgoing=true;
        if(original!=null) { m.number=original.number;m.time=original.time; }
        Map<String,Offer> additions=new HashMap<>();
        for (File file:paths) {
            if (!file.isFile() || !Protocol.safeName(file.getName())) throw new IOException("文件不可读、名称不安全或过长");
            int id=m.files.size(); m.files.add(new Protocol.Attachment(id,file.getName(),file.length(),file.lastModified()/1000));
            String hash=SecureIdentity.hashFile(file);m.files.get(id).sha256=hash;
            String relative=relatives.get(file.getCanonicalPath());
            if(relative!=null){
                if(!Protocol.safeRelativePath(relative))throw new IOException("文件夹相对路径无效");
                m.files.get(id).relativePath=relative;
            }
            m.localPaths.add(file.getCanonicalPath());
            Offer o=new Offer();
            o.file=file;
            o.storedOrigin=m.localPaths.get(m.localPaths.size()-1);
            o.size=file.length();
            o.modified=file.lastModified();
            o.expires=System.nanoTime()+TimeUnit.DAYS.toNanos(7);
            o.message=m;
            additions.put(m.number+":"+id,o);
            o.peer=peer; o.packet=m.number; o.id=id;
            o.deviceId=item.deviceId;o.fingerprint=item.fingerprint;o.sha256=hash;
        }
        byte[] bytes=Protocol.encode(m.number,login,host,Protocol.MESSAGE|Protocol.CHECK|Protocol.UTF8|(paths.isEmpty()?0:Protocol.FILE),text,
            paths.isEmpty()?null:Protocol.files(m.files),deviceId,null,security.fingerprint);
        item.message=m;item.bytes=bytes;item.last=System.nanoTime();
        return publishMessage(item,additions,original!=null,epoch);
    }
    private Message publishMessage(Pending item,Map<String,Offer> additions,boolean retry,int epoch)throws IOException {
        return publishMessage(item,additions,retry,epoch,()->true);
    }
    private Message publishMessage(Pending item,Map<String,Offer> additions,boolean retry,int epoch,java.util.function.BooleanSupplier valid)throws IOException {
        Message message=item.message;
        synchronized(StoredOffers.writer) {
            Map<String,Offer> next=null;Set<String> trim=Collections.emptySet();
            synchronized(gate) {
                if(closed||udp==null||transportEpoch!=epoch||!valid.getAsBoolean())throw new IOException("消息或网络已变化，请重新发送");
                if(!Objects.equals(item.deviceId,item.peer.deviceId)||!Objects.equals(item.fingerprint,item.peer.fingerprint))throw new IOException("联系人身份已变化，未提交发送");
                if(item.requireTrust&&!security.isTrusted(item.deviceId,item.fingerprint))throw new IOException("设备信任已撤销，未提交发送");
                if(pending.containsKey(message.number))throw new IOException("此消息正在发送或已送达");
                if(pending.size()>=256)throw new IOException("等待送达的消息过多，请等待对方上线后继续");
                if(!additions.isEmpty()){
                    if(retry)additions.entrySet().removeIf(entry->isOfferCompleted(offers.get(entry.getKey())));
                    trim=capacityRemovals(additions.size(),additions.keySet());
                    next=new HashMap<>(offers);next.keySet().removeAll(trim);next.putAll(additions);
                }
            }
            if(next!=null)saveOffers(next);
            if(closed){if(next!=null)saveOffers();throw new IOException("发送服务已关闭");}
            Message notification=message.copy();
            synchronized(gate){offers.keySet().removeAll(trim);offers.putAll(additions);pending.put(message.number,item);}
            listener.message(item.peer,notification,retry);
            fileWorkers.execute(()->sendSecurePending(item));return message.copy();
        }
    }
    private void tick() {
        if (closed) return;
        try {
            long now=System.nanoTime(); boolean changed=false; List<InetSocketAddress> probes=new ArrayList<>(); List<Peer> syncTargets=new ArrayList<>(),idleTargets=new ArrayList<>();
            long wall=System.currentTimeMillis();if(!loopback&&wall-lastMaintenance>30000){switchNetwork(null);networkDirty.set(true);}lastMaintenance=wall;
            boolean dirty=networkDirty.getAndSet(false);
            long interval=now-fastRefreshUntil<0?TimeUnit.SECONDS.toNanos(1):TimeUnit.SECONDS.toNanos(networkAvailable?30:3);
            if(dirty || now-refreshAt>=interval)refreshNow();
            List<Offer> expired=new ArrayList<>();synchronized (gate) {
                Iterator<Pending> it=pending.values().iterator();
                while (it.hasNext()) {
                    Pending p=it.next(); if (p.canceled||p.sending.get()||p.transmitting.get()||p.delivered||now-p.last<TimeUnit.SECONDS.toNanos(2)) continue;
                    if (p.attempts>=4) { it.remove(); p.message.state="未确认送达，请检查网络后重发";listener.message(p.peer,p.message.copy(),true); }
                    else {
                        p.attempts++;
                        p.last=now;
                        fileWorkers.execute(()->sendSecurePending(p));
                    }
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
            for(Offer offer:expired)endOffer(offer,"邀请已过期，请重新发送");
            for (InetSocketAddress target:probes) try { probe(target); } catch (IOException ignored) { }
            for (Peer target:syncTargets) scheduleSync(target);
            for (Peer target:idleTargets) scheduleSync(target,false,true);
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
            try {
                probeWorkers.execute(()->{
                    try {probeTcp(target);}
                    finally {synchronized(gate){activeTcpProbes.remove(target);}}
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
            if(known!=null&&known.online&&known.misses==0&&known.lastSeen-verifyFrom>=0&&now-known.lastSeen<TimeUnit.SECONDS.toNanos(1))return;
        }
        boolean connected=false, discovered=false;
        Socket socket=new Socket(Proxy.NO_PROXY);
        synchronized(gate){
            probeSockets.add(socket);
            if(closed){probeSockets.remove(socket);closeSocket(socket);return;}
        }
        try {
            socket=connectSocket(socket,target,probeSockets,null,(active,endpoint)->active.connect(endpoint,1200));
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
        finally {closeSocket(socket);synchronized(gate){probeSockets.remove(socket);}}
        if(connected&&!discovered&&known!=null&&security!=null&&known.fingerprint!=null&&security.isTrusted(known.deviceId,known.fingerprint)) {
            try {verifyPeer(known);}catch(IOException|RuntimeException ignored){ }
            scheduleSync(known);
        }
    }
    private boolean hasPendingFor(String targetDeviceId,String targetFingerprint) {
        if(targetDeviceId==null||targetFingerprint==null)return false;
        synchronized(gate) {
            for(Pending item:pending.values())if(!item.requireTrust&&!item.delivered&&!item.canceled&&targetDeviceId.equals(item.deviceId)&&targetFingerprint.equals(item.fingerprint))return true;
            for(PendingDownload pd:pendingDownloads)if(!pd.requireTrust&&!pd.claimed.get()&&targetDeviceId.equals(pd.deviceId)&&targetFingerprint.equals(pd.fingerprint))return true;
            return false;
        }
    }
    static boolean idleSyncDue(Peer peer,long now) {
        if(peer.nextSync==null)peer.nextSync=now+TimeUnit.SECONDS.toNanos((peer.deviceId.hashCode()&Integer.MAX_VALUE)%3);
        return now-peer.nextSync>=0;
    }
    private void scheduleSync(Peer peer) {scheduleSync(peer,false);}
    private void scheduleSync(Peer peer,boolean movedCandidate) {
        scheduleSync(peer,movedCandidate,false);
    }
    private void scheduleSync(Peer peer,boolean movedCandidate,boolean idle) {
        if(closed||!started||security==null||peer==null||peer.deviceId==null||peer.fingerprint==null)return;
        String key=movedCandidate?peer.deviceId+":candidate":peer.deviceId;
        int epoch;synchronized(gate){if(activeSyncPeers.contains(key)||!(idle?queuedIdleSync:activeSyncPeers).add(key))return;epoch=transportEpoch;}
        try {
            (idle?idleSyncWorkers:probeWorkers).execute(()->{
                boolean claimed=!idle;
                try {
                    synchronized(gate){if(closed||transportEpoch!=epoch)return;
                        if(idle){if(!peer.online||!idleSyncDue(peer,System.nanoTime())||!activeSyncPeers.add(key))return;claimed=true;}
                        if(!movedCandidate)for(Peer known:peers.values())if(peer.deviceId.equals(known.deviceId)&&known.endpoint.equals(peer.endpoint)){
                            known.nextSync=System.nanoTime()+TimeUnit.SECONDS.toNanos(known.nextSync!=null?3:1+(peer.deviceId.hashCode()&Integer.MAX_VALUE)%3);break;}
                    }
                    syncPeer(peer);
                } finally {synchronized(gate){if(claimed)activeSyncPeers.remove(key);if(idle)queuedIdleSync.remove(key);}}
            });
        } catch(RejectedExecutionException e) {
            synchronized(gate){(idle?queuedIdleSync:activeSyncPeers).remove(key);}
        }
    }
    private void syncPeer(Peer peer) {
        if(closed||!started||security==null||peer.deviceId==null||peer.fingerprint==null)return;
        InetSocketAddress target=peer.endpoint;
        if(loopback&&!target.getAddress().isLoopbackAddress())return;
        try {if(!loopback&&socketBinding!=null&&!socketBinding.allows(target.getAddress()))return;}
        catch(IOException ignored){return;}
        Socket raw=new Socket(Proxy.NO_PROXY);
        synchronized(gate){
            probeSockets.add(raw);
            if(closed){probeSockets.remove(raw);closeSocket(raw);return;}
        }
        try {
            raw=connectSocket(raw,target,probeSockets,null,(active,endpoint)->active.connect(endpoint,2500));
            Socket active=raw;active.setSoTimeout(5000);
            active.getOutputStream().write(new byte[]{'F','Q','2','\n'});
            try(SSLSocket socket=authenticatedClient(active,peer.fingerprint)) {
                socket.setSoTimeout(15000);
                Protocol.Packet remote=authenticateSecureClient(socket,peer.deviceId,peer.fingerprint,peer.name,true);
                SecureIdentity.writeText(socket.getOutputStream(),"S\n"+port);
                SecureIdentity.writeFrame(socket.getOutputStream(),secureSyncHello());
                String candidateAvatar=peer.avatar;
                if(candidateAvatar!=null&&remote.avatarDigest!=null&&remote.avatarDigest.equals(SecureIdentity.hash(candidateAvatar.getBytes(java.nio.charset.StandardCharsets.UTF_8))))remote.avatar=candidateAvatar;
                Peer verified=upsertPeer(remote,target,true);if(verified==null)return;
                while(!closed) {
                    String cmd=SecureIdentity.readText(socket.getInputStream(),1024);
                    if("OK".equals(cmd))break;
                    if("M".equals(cmd)) {
                        Protocol.Packet msg=Protocol.parse(SecureIdentity.readFrame(socket.getInputStream(),60000));
                        if(msg==null||!peer.deviceId.equals(msg.deviceId)||!peer.fingerprint.equals(msg.fingerprint)||(msg.mode()!=Protocol.MESSAGE
                            &&msg.mode()!=Protocol.RELEASE))throw new IOException("同步消息无效");
                        handle(msg,target,true);
                        SecureIdentity.writeText(socket.getOutputStream(),"OK");
                    } else if(cmd.startsWith("D\n")) {
                        String[] f=cmd.substring(2).split(":");
                        if(f.length>=3) {
                            long number=Long.parseLong(f[0],16),id=Long.parseLong(f[1],16),offset=Long.parseLong(f[2],16);
                            try {fileWorkers.execute(()->pushSecureFile(verified,number,id,offset));}catch(RejectedExecutionException ignored){}
                        }
                    } else if(cmd.startsWith("R\n")) {
                        String[] fields=cmd.substring(2).split(":");if(fields.length!=2||Protocol.normalizeDeviceId(fields[0])==null)throw new IOException("回连请求无效");
                        String ticket=fields[0],key=peer.deviceId+":"+ticket;int servicePort=Integer.parseInt(fields[1]),epoch;
                        synchronized(gate){if(activeReverseRequests.size()>=8||!activeReverseRequests.add(key))continue;epoch=transportEpoch;}
                        try{
                            fileWorkers.execute(()->{
                                try{
                                    serveReverse(target,servicePort,ticket,peer.deviceId,peer.fingerprint,epoch);
                                }
                                finally{
                                    synchronized(gate){
                                        activeReverseRequests.remove(key);
                                    }
                                }
                            });
                        }
                        catch(RejectedExecutionException e){synchronized(gate){activeReverseRequests.remove(key);}}
                    } else throw new IOException("未知同步响应");
                }
            }
        } catch(IOException|RuntimeException ignored) { }
        finally {closeSocket(raw);synchronized(gate){probeSockets.remove(raw);connectionFingerprints.remove(raw);}}
    }
    private void pushSecureFile(Peer peer,long number,long id,long offset) {
        Offer offer;
        synchronized(gate){offer=offers.get(number+":"+id);if(offer==null||offer.canceled||!offer.activeSockets.isEmpty())return;}
        if(offer==null||offer.deviceId==null||!offer.deviceId.equals(peer.deviceId)||!Objects.equals(offer.fingerprint,peer.fingerprint)||offset<0||offset>offer.size
            ||offer.expires<System.nanoTime())return;
        if(!offer.pushing.compareAndSet(false,true))return;
        Socket raw=null;
        try {
            raw=secureConnect(peer.endpoint);
            try(SSLSocket socket=authenticatedClient(raw,peer.fingerprint)) {
                socket.setSoTimeout(45000);
                Protocol.Packet remote=authenticateSecureClient(socket,peer.deviceId,peer.fingerprint,peer.name);
                upsertPeer(remote,peer.endpoint,true);
                synchronized(gate){if(offer.canceled||!offer.activeSockets.isEmpty())return;}
                SecureIdentity.writeText(socket.getOutputStream(),"P\n"+port);
                SecureIdentity.writeFrame(socket.getOutputStream(),Protocol.encode(sequence.incrementAndGet(),login,host,Protocol.GET_FILE|Protocol.UTF8,
                    Long.toHexString(number)+":"+Long.toHexString(id)+":"+Long.toHexString(offset)+":",null,deviceId,null,security.fingerprint));
                streamOffer(socket,number+":"+id,candidate->candidate==offer&&Objects.equals(candidate.deviceId,peer.deviceId)
                    &&Objects.equals(candidate.fingerprint,peer.fingerprint)&&offset>=0&&offset<=candidate.size&&candidate.activeSockets.isEmpty(),offset);
            }
        } catch(IOException|RuntimeException ignored) { }
        finally {
            offer.pushing.set(false);
            if(raw!=null){closeSocket(raw);releaseConnection(raw);}
        }
    }
    private void acceptLoop() {
        while (!closed && tcp!=null && !tcp.isClosed()) try {
            Socket client=tcp.accept();
            synchronized(gate) {
                connections.add(client);
                if(closed||connections.size()>8){connections.remove(client);client.close();continue;}
            }
            if(!loopback && socketBinding!=null) try { socketBinding.bindAccepted(client); } catch(IOException ignored) { }
            try { fileWorkers.execute(()->dispatchConnection(client)); } catch (RejectedExecutionException e) { synchronized (gate) { connections.remove(client); } client.close(); }
        } catch (IOException e) { if (!closed && tcp!=null && !tcp.isClosed()) listener.error("文件监听失败："+e.getMessage()); }
    }
    private void dispatchConnection(Socket client) {
        boolean handedOff=false;
        try {
            if(closed)return;
            if(!loopback&&socketBinding!=null&&!socketBinding.allows(client.getInetAddress()))return;
            RequestInput prefix=new RequestInput(client);prefix.begin(5000);
            if(prefix.read()!='F'||prefix.read()!='Q')return;
            int operation=prefix.read();if(prefix.read()!='\n')return;
            if(operation=='D')serveDiscovery(client,prefix);
            else if(operation=='2'&&security!=null)serveSecure(client);
            else if(operation=='R'&&security!=null)handedOff=acceptReverse(client,prefix);
        } catch(IOException|RuntimeException ignored) { }
        finally {if(!handedOff){closeSocket(client);releaseConnection(client);}}
    }
    private boolean acceptReverse(Socket socket,InputStream input)throws IOException {
        byte[] bytes=new byte[32];new DataInputStream(input).readFully(bytes);String ticket=new String(bytes,java.nio.charset.StandardCharsets.US_ASCII);
        synchronized(gate){ReverseRequest request=reverseRequests.get(ticket);if(request==null||!security.isTrusted(request.deviceId,request.fingerprint))return false;
            reverseRequests.remove(ticket);request.client=socket;connectionFingerprints.put(socket,request.fingerprint);closeSocket(request.direct);request.ready.countDown();return true;}
    }
    /** 回连只改变 TCP 建连方向，TLS 配对与共享、远控权限仍走原有检查。 */
    public Socket connectPeer(Peer peer,int targetPort)throws IOException {
        return connectPeer(peer,targetPort,new ConnectCancellation());
    }
    public Socket connectPeer(Peer peer,int targetPort,ConnectCancellation cancellation)throws IOException {
        Socket direct=new Socket(Proxy.NO_PROXY);ReverseRequest request=null;String ticket=UUID.randomUUID().toString().replace("-","");
        java.util.concurrent.atomic.AtomicReference<Socket> connecting=new java.util.concurrent.atomic.AtomicReference<>(direct);
        synchronized(gate){
            connections.add(direct);
            if(closed||cancellation.isCancelled()||connections.size()>8){connections.remove(direct);direct.close();throw new IOException("服务已关闭或连接任务过多");}
            connectionFingerprints.put(direct,peer.fingerprint);
            if(security.isTrusted(peer.deviceId,peer.fingerprint)){
                request=new ReverseRequest();
                request.deviceId=peer.deviceId;
                request.fingerprint=peer.fingerprint;
                request.port=targetPort;
                request.direct=direct;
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
    public void releaseConnection(Socket socket){synchronized(gate){connections.remove(socket);connectionFingerprints.remove(socket);}}
    private SSLSocket authenticatedClient(Socket raw,String fingerprint)throws IOException {
        synchronized(gate){connectionFingerprints.put(raw,fingerprint);}
        return security.client(raw,fingerprint);
    }
    private void serveReverse(InetSocketAddress endpoint,int servicePort,String ticket,String id,String fingerprint,int epoch) {
        int sharePort=port==65535?65534:port+1,phonePort=port>=65534?port-2:port+2;
        if(servicePort!=port&&servicePort!=sharePort&&servicePort!=phonePort)return;
        Socket socket=new Socket(Proxy.NO_PROXY);
        synchronized(gate){
            connections.add(socket);
            if(closed||epoch!=transportEpoch||connections.size()>8||!security.isTrusted(id,fingerprint)){connections.remove(socket);closeSocket(socket);return;}
        }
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
            if(servicePort==port)dispatchConnection(socket);else security.acceptReverse(servicePort,socket);
        }catch(IOException|RuntimeException ignored){}
        finally{closeSocket(socket);releaseConnection(socket);}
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
    private Socket secureConnect(InetSocketAddress endpoint)throws IOException {
        return secureConnect(endpoint,null);
    }
    private Socket secureConnect(InetSocketAddress endpoint,java.util.function.Consumer<Socket> beforeConnect)throws IOException {
        if(loopback&&!endpoint.getAddress().isLoopbackAddress())throw new IOException("测试模式不能访问局域网");
        Socket socket=new Socket(Proxy.NO_PROXY);
        synchronized(gate){
            connections.add(socket);
            if(closed||connections.size()>8){connections.remove(socket);socket.close();throw new IOException("服务已关闭或连接任务过多");}
        }
        try {
            socket=connectSocket(socket,endpoint,connections,beforeConnect,(active,target)->active.connect(target,8000));
            socket.setSoTimeout(5000);socket.getOutputStream().write(new byte[]{'F','Q','2','\n'});return socket;
        } catch(IOException|RuntimeException e){socket.close();releaseConnection(socket);throw e;}
    }
    private void sendSecurePending(Pending item) {
        if(item.delivered||item.canceled||!item.sending.compareAndSet(false,true))return;
        item.attemptStarted=System.nanoTime();
        item.directFailed=false;
        Socket raw=null;
        ScheduledFuture<?> nudge=null;
        try {
            nudge=timer.schedule(()->{
                if(!item.delivered&&!item.canceled&&item.connectingSocket!=null&&!closed) {
                    try{send(encode(Protocol.ENTRY|Protocol.CAP_UTF8|Protocol.FILE,Protocol.field(nickname),Protocol.field(group)),item.endpoint);}catch(IOException ignored){}
                }
            },150,TimeUnit.MILLISECONDS);
            raw=secureConnect(item.endpoint,s->{
                synchronized(gate){
                    if(item.canceled||item.delivered){
                        closeSocket(s);
                        throw new UncheckedIOException(new IOException("已取消发送"));
                    }
                    item.connectingSocket=s;
                }
            });
            if(item.delivered||item.canceled)return;
            try(SSLSocket socket=authenticatedClient(raw,item.fingerprint)) {
                socket.setSoTimeout(45000);
                Protocol.Packet remote=authenticateSecureClient(socket,item.deviceId,item.fingerprint,item.peer.name,false,item.requireTrust);
                if(item.delivered||item.canceled||!item.transmitting.compareAndSet(false,true))return;
                try {
                    if(item.delivered||item.canceled)return;
                    synchronized(gate){if(item.canceled||item.delivered||pending.get(item.message.number)!=item)return;}
                    SecureIdentity.writeText(socket.getOutputStream(),"M\n"+port);SecureIdentity.writeFrame(socket.getOutputStream(),item.bytes);
                    if(!"OK".equals(SecureIdentity.readText(socket.getInputStream(),1024)))throw new IOException("对方未接受消息或未完成配对");
                    synchronized(gate){
                        if(item.canceled||pending.get(item.message.number)!=item)return;
                        item.delivered=true;
                        item.message.state="已送达";
                        for(Offer offer:offers.values())if(offer.packet==item.message.number&&offer.peer.id().equals(item.peer.id()))offer.message=item.message;
                        pending.remove(item.message.number);
                    }
                    upsertPeer(remote,item.endpoint,true);
                    listener.message(item.peer,item.message.copy(),true);
                    if(!item.message.files.isEmpty())scheduleDeliverySnapshot();
                    if(!item.message.files.isEmpty()&&!closed) {
                        try{
                            timer.schedule(()->scheduleSync(item.peer),300,TimeUnit.MILLISECONDS);
                            timer.schedule(()->scheduleSync(item.peer),1200,TimeUnit.MILLISECONDS);
                        }
                        catch(RejectedExecutionException ignored){
                        }
                    }
                } finally {
                    item.transmitting.set(false);
                }
            }
        } catch(IOException|RuntimeException e) {
            if(e instanceof UncheckedIOException&&item.canceled)return;
            item.directFailed=true;
            if(item.delivered||item.canceled)return;
            if(e instanceof SecureIdentity.TrustException||e instanceof javax.net.ssl.SSLException){
                synchronized(gate){
                    if(item.canceled||item.delivered||pending.get(item.message.number)!=item)return;
                    pending.remove(item.message.number);item.message.state="身份核对未通过，未确认送达";
                }
                listener.message(item.peer,item.message.copy(),true);
            }
            else if(heartbeatRetry>=TimeUnit.SECONDS.toNanos(1)&&!closed) {
                long waitUntil=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(2200);
                while(!item.delivered&&!item.canceled&&!closed&&System.nanoTime()<waitUntil) {
                    try{Thread.sleep(50);}catch(InterruptedException ie){Thread.currentThread().interrupt();break;}
                }
                if(item.delivered||item.canceled)return;
            }
            if(!closed&&!item.delivered&&!item.canceled)listener.error("加密发送未完成："+e.getMessage());
        } finally {
            if(nudge!=null)nudge.cancel(false);
            synchronized(gate){item.connectingSocket=null;}
            if(raw!=null){closeSocket(raw);releaseConnection(raw);}
            item.last=System.nanoTime();
            item.sending.set(false);
        }
    }
    private void streamOffer(SSLSocket socket,String key,java.util.function.Predicate<Offer> authorize,long offset)throws IOException {
        long[] versionOut=new long[1];Offer[] selected=new Offer[1];
        if(!tryBeginOfferStream(key,authorize,socket,versionOut,selected)) {
            boolean revoked;
            synchronized(gate){Offer current=offers.get(key);revoked=!closed&&(current==null||(current.canceled||current.expires<System.nanoTime())&&authorize.test(current));}
            if(revoked)SecureIdentity.writeText(socket.getOutputStream(),"REVOKED");
            throw new IOException("文件授权无效或已取消");
        }
        Offer offer=selected[0];long version=versionOut[0];
        AtomicLong lastWrite=new AtomicLong(System.nanoTime());
        ScheduledFuture<?> deadline=timer.scheduleWithFixedDelay(()->{
            if(System.nanoTime()-lastWrite.get()>TimeUnit.SECONDS.toNanos(60))try{
                socket.close();
            }
            catch(IOException ignored){
            }
        },5,5,TimeUnit.SECONDS);
        try {
            if(!sourceUnchanged(offer))throw new IOException("源文件已改变");
            SecureIdentity.writeText(socket.getOutputStream(),"OK\n"+offer.size+"\n"+offer.sha256);
            TransferRate rate=new TransferRate(offset);long startedAt=System.nanoTime(),renewed=startedAt;long sent=offset;
            try(InputStream file=openOffer(offer,offset)) {
                progress(offer,version,(int)(offset*100.0/Math.max(1,offer.size)),"发送中",0);
                byte[] buffer=new byte[65536];
                while(sent<offer.size){
                    int count=file.read(buffer,0,(int)Math.min(buffer.length,offer.size-sent));
                    if(count<0)throw new EOFException("源文件读取中断");
                    socket.getOutputStream().write(buffer,0,count);
                    sent+=count;
                    lastWrite.set(System.nanoTime());
                    if(lastWrite.get()-renewed>=TimeUnit.SECONDS.toNanos(5)) {
                        renewed=lastWrite.get();synchronized(gate){offer.expires=renewed+TimeUnit.DAYS.toNanos(7);}
                    }
                    if(rate.update(sent,(System.nanoTime()-startedAt)/1000000.0))progress(offer,version,(int)(sent*100.0/Math.max(1,offer.size)),"发送中",rate.bytesPerSecond());
                }
            }
            socket.getOutputStream().flush();
            synchronized(gate){offer.expires=System.nanoTime()+TimeUnit.DAYS.toNanos(7);}
            deadline.cancel(false);
            socket.setSoTimeout(storedTimeoutMilliseconds(offer.size));
            progress(offer,version,100,TransferStage.AWAITING_SAVE);
            if(SecureIdentity.readText(socket.getInputStream(),128).equals("STORED\n"+offer.sha256)){
                try{
                    storeOfferCompletion(offer);
                }
                catch(IOException error){
                    listener.error("文件完成状态保存失败："+error.getMessage());
                    throw error;
                }
            } else throw new IOException("文件保存确认边界无效");
        } catch(IOException e){interruptedOfferStream(offer,socket,version);throw e;}
        finally {deadline.cancel(false);endOfferStream(offer,socket);}
    }
    private void serveSecure(Socket client)throws IOException {
        SSLSocket socket=security.server(client,true);try {
            synchronized(gate){connectionFingerprints.put(client,SecureIdentity.remoteFingerprint(socket));}
            socket.setSoTimeout(45000);Protocol.Packet identity=authenticateSecureServer(socket);if(identity==null)return;
            RequestInput input=new RequestInput(socket);
            input.begin(5000);
            String[] header=SecureIdentity.readText(input,128).split("\\n",-1);
            if(header.length!=2)throw new IOException("安全报文无效");
            int senderPort=Integer.parseInt(header[1]);
            if(senderPort<1024||senderPort>65535)throw new IOException("安全端口无效");
            Protocol.Packet packet=Protocol.parse(SecureIdentity.readFrame(input,60000));
            if(packet==null||!identity.deviceId.equals(packet.deviceId)||!identity.login.equals(packet.login))throw new IOException("安全报文无效");
            String fingerprint=SecureIdentity.remoteFingerprint(socket);
            if(!fingerprint.equals(packet.fingerprint))throw new IOException("报文身份与证书不一致");
            socket.setSoTimeout(45000);InetSocketAddress endpoint=new InetSocketAddress(socket.getInetAddress(),senderPort);
            if("M".equals(header[0])&&(packet.mode()==Protocol.MESSAGE||packet.mode()==Protocol.RELEASE)){handle(packet,endpoint,true);SecureIdentity.writeText(socket.getOutputStream(),"OK");return;}
            if("V".equals(header[0])&&packet.mode()==Protocol.ENTRY){upsertPeer(packet,endpoint,true);SecureIdentity.writeText(socket.getOutputStream(),"OK");return;}
            if("S".equals(header[0])&&(packet.mode()==Protocol.ENTRY||packet.mode()==Protocol.ABSENCE)) {
                    upsertPeer(packet,endpoint,true);
                    long waitNs=0;
                    synchronized(gate) {
                        long now=System.nanoTime();
                        for(Pending item:pending.values())if(!item.delivered&&!item.canceled&&packet.deviceId.equals(item.deviceId)&&fingerprint.equals(item.fingerprint)
                            &&!item.directFailed){
                            long rem=TimeUnit.MILLISECONDS.toNanos(120)-(now-item.attemptStarted);
                            if(rem>waitNs)waitNs=rem;
                        }
                        for(PendingDownload pd:pendingDownloads)if(!pd.claimed.get()&&packet.deviceId.equals(pd.deviceId)&&fingerprint.equals(pd.fingerprint)
                            &&!pd.directFailed){
                            long rem=TimeUnit.MILLISECONDS.toNanos(600)-(now-pd.createdAt);
                            if(rem>waitNs)waitNs=rem;
                        }
                    }
                    synchronized(gate){for(PendingRelease item:pendingReleases.values())if(packet.deviceId.equals(item.deviceId)&&fingerprint.equals(item.fingerprint)){waitNs=0;break;}}
                    if(waitNs>0)try{Thread.sleep(TimeUnit.NANOSECONDS.toMillis(waitNs)+5);}catch(InterruptedException e){Thread.currentThread().interrupt();}
                    List<Pending> due=new ArrayList<>();
                    synchronized(gate) {
                        for(Pending item:pending.values())if(!item.delivered&&!item.canceled&&packet.deviceId.equals(item.deviceId)&&fingerprint.equals(item.fingerprint))due.add(item);
                    }
                    due.sort(Comparator.comparingLong(a->a.message.number));
                    for(Pending item:due) {
                        // 逐条占用发送权，前一条中断时后续消息仍能重试。
                        if(!item.transmitting.compareAndSet(false,true))continue;
                        try {
                            synchronized(gate){if(item.delivered||item.canceled||pending.get(item.message.number)!=item||!security.isTrusted(item.deviceId,item.fingerprint))continue;}
                            synchronized(gate){if(item.delivered||item.canceled||pending.get(item.message.number)!=item)continue;}
                            SecureIdentity.writeText(socket.getOutputStream(),"M");
                            SecureIdentity.writeFrame(socket.getOutputStream(),item.bytes);
                            if("OK".equals(SecureIdentity.readText(socket.getInputStream(),1024))) {
                                Socket connecting;boolean delivered=false;
                                synchronized(gate){
                                    if(!item.canceled&&pending.get(item.message.number)==item){
                                        item.delivered=true;
                                        item.message.state="已送达";
                                        for(Offer offer:offers.values())if(offer.packet==item.message.number
                                            &&offer.peer.id().equals(item.peer.id()))offer.message=item.message;
                                        connecting=item.connectingSocket;
                                        item.connectingSocket=null;
                                        pending.remove(item.message.number);
                                        delivered=true;
                                    }
                                    else connecting=null;
                                }
                                if(connecting!=null)try{connecting.close();}catch(IOException ignored){}
                                if(!delivered)continue;
                                listener.message(item.peer,item.message.copy(),true);
                                if(!item.message.files.isEmpty())scheduleDeliverySnapshot();
                                if(!item.message.files.isEmpty()&&!closed) {
                                    try{
                                        timer.schedule(()->scheduleSync(item.peer),300,TimeUnit.MILLISECONDS);
                                        timer.schedule(()->scheduleSync(item.peer),1200,TimeUnit.MILLISECONDS);
                                    }
                                    catch(RejectedExecutionException ignored){
                                    }
                                }
                            }
                        } finally {
                            item.last=System.nanoTime();
                            item.transmitting.set(false);
                        }
                    }
                    List<PendingDownload> pulls=new ArrayList<>();
                    syncReleases(socket,packet.deviceId,fingerprint);
                    synchronized(gate) {
                        for(PendingDownload pd:pendingDownloads)if(!pd.claimed.get()&&packet.deviceId.equals(pd.deviceId)&&fingerprint.equals(pd.fingerprint))pulls.add(pd);
                    }
                    for(PendingDownload pd:pulls) {
                        SecureIdentity.writeText(socket.getOutputStream(),"D\n"+Long.toHexString(pd.packet)+":"+Long.toHexString(pd.fileId)+":"+Long.toHexString(pd.offset));
                    }
                    if(packet.reverseConnections){
                        Map<String,ReverseRequest> requests=new LinkedHashMap<>();
                        synchronized(gate){
                            for(Map.Entry<String,ReverseRequest> entry:reverseRequests.entrySet())if(packet.deviceId.equals(entry.getValue().deviceId)
                                &&fingerprint.equals(entry.getValue().fingerprint))requests.put(entry.getKey(),entry.getValue());
                        }
                        for(Map.Entry<String,ReverseRequest> entry:requests.entrySet())SecureIdentity.writeText(socket.getOutputStream(),"R\n"+entry.getKey()+":"+entry.getValue().port);}
                    SecureIdentity.writeText(socket.getOutputStream(),"OK");
                    return;
            }
            if("P".equals(header[0])&&packet.mode()==Protocol.GET_FILE) {
                upsertPeer(identity,endpoint,true);
                String[] fields=packet.body.split(":");if(fields.length<3)throw new IOException("文件请求无效");
                long number=Long.parseLong(fields[0],16),id=Long.parseLong(fields[1],16),offset=Long.parseLong(fields[2],16);
                PendingDownload match=null;Socket direct=null;
                synchronized(gate) {
                    for(PendingDownload pd:pendingDownloads) {
                        if(packet.deviceId.equals(pd.deviceId)&&fingerprint.equals(pd.fingerprint)&&pd.packet==number&&pd.fileId==id&&pd.offset==offset&&pd.claimed.compareAndSet(false,true)) {
                            match=pd;pendingDownloads.remove(pd);pd.pushedClient=client;pd.pushedSocket=socket;direct=pd.directSocket;pd.ready.countDown();break;
                        }
                    }
                }
                if(match==null)return;
                if(direct!=null)try{direct.close();}catch(IOException ignored){}
                try{while(!match.done.await(1,TimeUnit.SECONDS)&&!closed&&!client.isClosed()){} }catch(InterruptedException e){Thread.currentThread().interrupt();}
                return;
            }
            if(!"F".equals(header[0])||packet.mode()!=Protocol.GET_FILE)throw new IOException("未知安全操作");
            upsertPeer(identity,endpoint,true);
            if(identity.batchFiles)synchronized(gate){fileBatchPeers.put(client,identity.deviceId);}
            try {
                int limit=identity.batchFiles?BATCH_FILE_LIMIT:1;
                for(int index=0;index<limit;index++) {
                    if(!security.isTrusted(identity.deviceId,fingerprint))throw new IOException("设备信任已撤销");
                    String[] fields=packet.body.split(":");
                    if(fields.length<3)throw new IOException("文件请求无效");
                    long number=Long.parseLong(fields[0],16),offset=Long.parseLong(fields[2],16),id=Long.parseLong(fields[1],16);
                    if(number<0||offset<0||id<0||id>Integer.MAX_VALUE)throw new IOException("文件请求无效");
                    socket.setSoTimeout(45000);
                    streamOffer(socket,number+":"+id,offer->Objects.equals(offer.deviceId,identity.deviceId)&&fingerprint.equals(offer.fingerprint)&&offset<=offer.size,offset);
                    if(!identity.batchFiles)break;
                    SecureIdentity.writeText(socket.getOutputStream(),index+1==limit?"DONE":"NEXT");
                    if(index+1==limit)break;
                    input.begin(BATCH_REQUEST_MILLISECONDS);
                    try{header=SecureIdentity.readText(input,128).split("\\n",-1);}
                    catch(EOFException|SocketTimeoutException idle){return;}
                    packet=Protocol.parse(SecureIdentity.readFrame(input,60000));
                    if(header.length!=2||!"F".equals(header[0])||Integer.parseInt(header[1])!=senderPort||packet==null||packet.mode()!=Protocol.GET_FILE||
                        !identity.deviceId.equals(packet.deviceId)||!identity.login.equals(packet.login)||!fingerprint.equals(packet.fingerprint))throw new IOException("批量文件报文身份或边界无效");
                }
            } finally {synchronized(gate){fileBatchPeers.remove(client);}if(identity.batchFiles)flushOfferCompletions();}
        }finally{socket.close();}
    }
    private void receiveSecureFile(Peer peer,long packet,Protocol.Attachment file,File destination,Transfer transfer,Progress progress)throws IOException {
        if(!Protocol.safeName(file.name)||file.size<0||!SecureIdentity.validFingerprint(file.sha256))throw new IOException("文件元数据或校验值无效");
        if(destination.exists())throw new IOException("目标已存在，不会覆盖");
        File part=resolvePartial(peer,packet,file,destination);boolean owned=false,revoked=false,reuseConnection=false,borrowedConnection=false;
        Socket raw=null;SSLSocket directTls=null;PendingDownload pd=null;ScheduledFuture<?> nudge=null;FileConnection channel=null;
        try {
            try(java.nio.channels.FileChannel output=java.nio.channels.FileChannel.open(part.toPath(),java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.WRITE,java.nio.file.StandardOpenOption.READ,java.nio.file.LinkOption.NOFOLLOW_LINKS);
            java.nio.channels.FileLock lock=output.tryLock()) {
                if(lock==null)throw new IOException("同一文件正在接收");owned=true;
                if(transfer.isCancelled())throw new IOException("已取消传输");
                long offset=output.size();if(offset>file.size){output.truncate(0);offset=0;}output.position(offset);requireSpace(destination.getAbsoluteFile().getParentFile(),file.size-offset);
                channel=takeFileConnection(peer);
                borrowedConnection=channel!=null;
                int receiveEpoch=transportEpoch();
                String[] response;
                while(true) {
                    if(transfer.isCancelled())throw new IOException("已取消传输");
                    if(receiveEpoch!=transportEpoch())throw new IOException("网络已变化，请重新接收");
                    pd=new PendingDownload(peer.deviceId,peer.fingerprint,packet,file.id,offset);
                    pd.requireTrust=transfer.requireTrust;
                    PendingDownload activePd=pd;
                    if(channel!=null) {
                        raw=channel.raw;directTls=channel.tls;pd.directSocket=raw;pd.claimed.set(true);transfer.attach(raw);
                    } else {
                        synchronized(gate){pendingDownloads.add(pd);}
                        nudge=timer.schedule(()->{
                            if(!activePd.claimed.get()&&!closed) {
                                try{send(encode(Protocol.ENTRY|Protocol.CAP_UTF8|Protocol.FILE,Protocol.field(nickname),Protocol.field(group)),peer.endpoint);}catch(IOException ignored){}
                            }
                        },150,TimeUnit.MILLISECONDS);
                    }
                    long waitUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
                    IOException connectError=null;
                    if(channel==null)try {
                        raw=secureConnect(peer.endpoint,s->{
                            activePd.directSocket=s;
                            connectionFingerprints.put(s,peer.fingerprint);
                            try{transfer.attach(s);}catch(IOException e){throw new UncheckedIOException(e);}
                        });
                        directTls=authenticatedClient(raw,peer.fingerprint);
                        directTls.setSoTimeout(45000);
                        Protocol.Packet remote=authenticateSecureClient(directTls,peer.deviceId,peer.fingerprint,peer.name,false,transfer.requireTrust);
                        upsertPeer(remote,peer.endpoint,true);
                        if(pd.claimed.compareAndSet(false,true)) {
                            synchronized(gate){pendingDownloads.remove(pd);}
                            if(remote.batchFiles)channel=createFileConnection(raw,directTls,peer);
                        } else {
                            try{directTls.close();}catch(IOException ignored){}directTls=null;
                        }
                    } catch(UncheckedIOException e) {
                        connectError=e.getCause();
                        if(directTls!=null){closeSocket(directTls);directTls=null;}
                    } catch(IOException e) {
                        connectError=e;
                        if(directTls!=null){closeSocket(directTls);directTls=null;}
                    }
                    if(directTls==null) {
                        pd.directFailed=true;
                        if(raw!=null){closeSocket(raw);releaseConnection(raw);raw=null;}
                        if(transfer.isCancelled())throw new IOException("已取消传输");
                        String msg=connectError==null?null:connectError.getMessage();
                        if(connectError instanceof SecureIdentity.TrustException||connectError instanceof javax.net.ssl.SSLException||"服务已关闭或连接任务过多".equals(msg)
                            ||"测试模式不能访问局域网".equals(msg)||"策略拒绝连接".equals(msg))throw connectError;
                        while(pd.pushedSocket==null&&heartbeatRetry>=TimeUnit.SECONDS.toNanos(1)&&System.nanoTime()<waitUntil) {
                            if(transfer.isCancelled()||closed)throw new IOException("已取消传输");
                            try{if(pd.ready.await(100,TimeUnit.MILLISECONDS))break;}
                            catch(InterruptedException ie){Thread.currentThread().interrupt();throw new IOException("已取消传输");}
                        }
                        if(pd.pushedSocket==null)throw connectError!=null?connectError:new IOException("加密连接超时。");
                        transfer.attach(pd.pushedClient);
                    }
                    if(directTls==null)response=SecureIdentity.readText(pd.pushedSocket.getInputStream(),256).split("\\n",-1);
                    else {
                        byte[] request=Protocol.encode(sequence.incrementAndGet(),login,host,Protocol.GET_FILE|Protocol.UTF8,
                            Long.toHexString(packet)+":"+Integer.toHexString(file.id)+":"+Long.toHexString(offset)+":",null,deviceId,null,security.fingerprint);
                        if(transfer.isCancelled())throw new IOException("已取消传输");
                        try {
                            SecureIdentity.writeText(directTls.getOutputStream(),"F\n"+port);SecureIdentity.writeFrame(directTls.getOutputStream(),request);
                            response=SecureIdentity.readText(directTls.getInputStream(),256).split("\\n",-1);break;
                        } catch(IOException error) {
                            if(!borrowedConnection||transfer.isCancelled()||channel.epoch!=transportEpoch()||!security.isTrusted(peer.deviceId,peer.fingerprint)||
                                !(error instanceof EOFException||error instanceof SocketException))throw error;
                            // 重试重新登记反向 P，沿用新任务的信任、代次和取消检查。
                            borrowedConnection=false;closeFileConnection(channel);channel=null;
                            directTls=null;raw=null;
                            if(nudge!=null){nudge.cancel(false);nudge=null;}
                            synchronized(gate){pendingDownloads.remove(pd);}
                            pd.done.countDown();
                            continue;
                        }
                    }
                    break;
                }
                SSLSocket socket=directTls!=null?directTls:pd.pushedSocket;
                if(response.length==1&&response[0].equals("REVOKED")){revoked=true;throw new OfferRevokedException();}
                if(response.length!=3||!response[0].equals("OK")||!response[1].equals(Long.toString(file.size))||!response[2].equals(file.sha256))throw new IOException("发送方文件信息已变化");
                if(progress!=null)progress.update((int)(offset*100.0/Math.max(1,file.size)),0);
                byte[] buffer=new byte[65536];long received=offset;TransferRate rate=new TransferRate(offset);long startedAt=System.nanoTime();
                while(received<file.size){
                    if(transfer.isCancelled())throw new IOException("已取消传输");
                    int count=socket.getInputStream().read(buffer,0,(int)Math.min(buffer.length,file.size-received));
                    if(count<0)throw new IOException("传输中断，已保留断点");
                    java.nio.ByteBuffer bytes=java.nio.ByteBuffer.wrap(buffer,0,count);
                    while(bytes.hasRemaining())output.write(bytes);
                    received+=count;
                    if(rate.update(received,(System.nanoTime()-startedAt)/1000000.0)
                        &&progress!=null)progress.update((int)(received*100.0/Math.max(1,file.size)),rate.bytesPerSecond());
                }
                output.force(true);output.position(0);if(progress!=null)progress.stage("正在校验");
                java.security.MessageDigest sha;try{sha=java.security.MessageDigest.getInstance("SHA-256");}catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
                java.nio.ByteBuffer bufferView=java.nio.ByteBuffer.wrap(buffer);int count;
                while((count=output.read(bufferView))>0){if(transfer.isCancelled())throw new IOException("已取消传输");sha.update(buffer,0,count);bufferView.clear();}
                StringBuilder hash=new StringBuilder();for(byte value:sha.digest())hash.append(String.format(Locale.ROOT,"%02x",value&255));
                if(!hash.toString().equals(file.sha256)){output.truncate(0);throw new IOException("文件校验失败，已清除错误断点");}
            }
            if(transfer.isCancelled())throw new IOException("已取消传输");Files.move(part.toPath(),destination.toPath());
            SSLSocket socket=directTls!=null?directTls:pd.pushedSocket;
            // 本地提交成功后仍要继续 SAF 导出；远端边界丢失只丢弃复用连接。
            try {
                SecureIdentity.writeText(socket.getOutputStream(),"STORED\n"+file.sha256);
                if(channel!=null) {
                    String boundary=SecureIdentity.readText(socket.getInputStream(),16);
                    if(!"NEXT".equals(boundary)&&!"DONE".equals(boundary))throw new IOException("批量文件边界确认无效，连接已丢弃");
                    channel.files++;reuseConnection="NEXT".equals(boundary);
                } else queueRelease(peer,"stored:"+packet+":"+file.id+":"+file.sha256);
            }catch(IOException e){queueRelease(peer,"stored:"+packet+":"+file.id+":"+file.sha256);listener.error("文件已校验保存，远端确认待自动同步；连接已丢弃");}
            if(progress!=null)progress.update(100);
        } finally {
            if(nudge!=null)nudge.cancel(false);
            if(pd!=null){synchronized(gate){pendingDownloads.remove(pd);}pd.done.countDown();}
            if(channel!=null&&reuseConnection)transfer.detach(raw);
            if(channel!=null) {
                if(reuseConnection)returnFileConnection(channel,transfer);else closeFileConnection(channel);
                directTls=null;raw=null;
            }
            if(directTls!=null)try{directTls.close();}catch(IOException ignored){}
            if(raw!=null){closeSocket(raw);releaseConnection(raw);}
            if(owned&&(revoked||transfer.isCancelled()&&!transfer.isPaused()||part.length()==0))Files.deleteIfExists(part.toPath());
        }
    }
    private InputStream openOffer(Offer offer,long offset)throws IOException {
        if(offer.source!=null)return offer.source.open(offset);
        FileInputStream input=new FileInputStream(offer.file);
        try{
            input.getChannel().position(offset);
            return input;
        }
        catch(IOException e){
            input.close();
            throw e;
        }
    }
    private byte[] secureHello(){
        byte[] hello=Protocol.encode(0,login,host,Protocol.ENTRY|Protocol.UTF8,Protocol.field(nickname),Protocol.field(group),deviceId,null,security.fingerprint),
            suffix=("FQBATCH=1\0FQAVH="+SecureIdentity.hash(avatar.getBytes(java.nio.charset.StandardCharsets.UTF_8))+"\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII),result=Arrays.copyOf(hello,hello.length+suffix.length);
        System.arraycopy(suffix,0,result,hello.length,suffix.length);return result;
    }
    private byte[] secureSyncHello(){
        byte[] hello=Protocol.encode(0,login,host,Protocol.ABSENCE|Protocol.UTF8,Protocol.field(nickname),Protocol.field(group),deviceId,null,security.fingerprint),
            suffix=("FQREV=1\0FQAVH="+SecureIdentity.hash(avatar.getBytes(java.nio.charset.StandardCharsets.UTF_8))+"\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII),result=Arrays.copyOf(hello,hello.length+suffix.length);
        System.arraycopy(suffix,0,result,hello.length,suffix.length);
        return result;
    }
    private Socket securePeerConnect(Peer peer)throws IOException{
        Socket socket=connectPeer(peer,peer.endpoint.getPort());
        try{
            socket.getOutputStream().write(new byte[]{
                'F','Q','2','\n'
            });
            return socket;
        }
        catch(IOException e){
            closeSocket(socket);
            releaseConnection(socket);
            throw e;
        }
    }
    private void requireSecurePeer(String id,String fingerprint)throws IOException {
        if(id==null||fingerprint==null)throw new IOException("对方版本过旧，不支持加密通信，请升级至 0.8 及以上版本。");
        if(security==null)throw new IOException("本机加密身份未就绪，请重新连接。");
    }
    public void requireSecurePeer(Peer peer)throws IOException {requireSecurePeer(peer.deviceId,peer.fingerprint);}
    public void verifyPeer(Peer peer)throws IOException {
        verifyPeer(peer,null);
    }
    public void verifyPeer(Peer peer,Transfer transfer)throws IOException {
        requireSecurePeer(peer);
        ConnectCancellation cancellation=new ConnectCancellation();Socket raw=null;
        if(transfer!=null)synchronized(transfer){if(transfer.isCancelled())throw new IOException("已取消发送");transfer.connecting=cancellation;}
        try {
        raw=connectPeer(peer,peer.endpoint.getPort(),cancellation);
        if(transfer!=null)transfer.attach(raw);
        raw.getOutputStream().write(new byte[]{'F','Q','2','\n'});
        try(SSLSocket tls=authenticatedClient(raw,peer.fingerprint)){
            Protocol.Packet remote=authenticateSecureClient(tls,peer.deviceId,peer.fingerprint,peer.name);
            SecureIdentity.writeText(tls.getOutputStream(),"V\n"+port);
            SecureIdentity.writeFrame(tls.getOutputStream(),secureHello());
            if(!"OK".equals(SecureIdentity.readText(tls.getInputStream(),16)))throw new IOException("身份验证未完成");
            upsertPeer(remote,peer.endpoint,true);
        }
        } finally{
            if(transfer!=null)synchronized(transfer){transfer.detach(raw);if(transfer.connecting==cancellation)transfer.connecting=null;}
            cancellation.close();closeSocket(raw);if(raw!=null)releaseConnection(raw);
        }
    }
    private Protocol.Packet authenticateSecureClient(SSLSocket socket,String id,String fingerprint,String name)throws IOException {
        return authenticateSecureClient(socket,id,fingerprint,name,false);
    }
    private Protocol.Packet authenticateSecureClient(SSLSocket socket,String id,String fingerprint,String name,boolean sync)throws IOException {
        return authenticateSecureClient(socket,id,fingerprint,name,sync,false);
    }
    private Protocol.Packet authenticateSecureClient(SSLSocket socket,String id,String fingerprint,String name,boolean sync,boolean requireTrust)throws IOException {
        socket.setSoTimeout(45000);SecureIdentity.writeFrame(socket.getOutputStream(),sync?secureSyncHello():secureHello());
        RequestInput hello=new RequestInput(socket);hello.begin(5000);Protocol.Packet remote=Protocol.parse(SecureIdentity.readFrame(hello,Protocol.HELLO_FRAME_BYTES));
        if(remote==null||!id.equals(remote.deviceId)||!fingerprint.equals(remote.fingerprint))throw new IOException("对方设备身份与所选联系人不一致");
        boolean accepted=requireTrust||sync&&!hasPendingFor(id,fingerprint)?security.isTrusted(id,fingerprint):security.ensureTrusted(id,fingerprint,name);SecureIdentity.writeText(socket.getOutputStream(),accepted?"YES":"NO");
        RequestInput response=new RequestInput(socket);
        response.begin(45000);
        if(!accepted||!"YES".equals(SecureIdentity.readText(response,16)))throw new SecureIdentity.TrustException("设备配对未通过，请在两端核对后重试");
        return remote;
    }
    private Protocol.Packet authenticateSecureServer(SSLSocket socket)throws IOException {
        RequestInput hello=new RequestInput(socket);hello.begin(5000);Protocol.Packet remote=Protocol.parse(SecureIdentity.readFrame(hello,Protocol.HELLO_FRAME_BYTES));
        if(remote==null||remote.deviceId==null||!SecureIdentity.remoteFingerprint(socket).equals(remote.fingerprint))throw new IOException("加密连接身份无效");
        SecureIdentity.writeFrame(socket.getOutputStream(),secureHello());
        boolean accepted=remote.mode()==Protocol.ABSENCE
            ?(security.isTrusted(remote.deviceId,remote.fingerprint)||(hasPendingFor(remote.deviceId,remote.fingerprint)&&security.ensureTrusted(remote.deviceId,remote.fingerprint,remote.body)))
            :security.ensureTrusted(remote.deviceId,remote.fingerprint,remote.body);
        RequestInput response=new RequestInput(socket);
        response.begin(45000);
        boolean other="YES".equals(SecureIdentity.readText(response,16));
        SecureIdentity.writeText(socket.getOutputStream(),accepted&&other?"YES":"NO");
        return accepted&&other?remote:null;
    }
    private void progress(Offer offer,long version,int percent,String state) {
        progress(offer,version,percent,state,0);
    }
    private void progress(Offer offer,long version,int percent,String state,double bytesPerSecond) {
        synchronized(gate) {
            if(version!=offer.progressVersion)return;
            if(isOfferCompleted(offer)&&!"对方已校验保存".equals(state)) {
                if("发送中".equals(state))state=TransferStage.REPLAY_SENDING;
                else if(TransferStage.AWAITING_SAVE.equals(state))state=TransferStage.REPLAY_AWAITING_SAVE;
                else if("传输中断或保存确认未送达".equals(state))state=TransferStage.REPLAY_INTERRUPTED;
                else return;
            } else { offer.percent=percent;offer.state=state; }
        }
        if(!closed)listener.fileProgress(offer.peer,offer.packet,offer.id,percent,state,bytesPerSecond);
    }
    private void endOffer(Offer offer,String state) {int percent;long version;synchronized(gate){if(isOfferCompleted(offer))return;percent=offer.percent;version=++offer.progressVersion;}progress(offer,version,percent,state);}
    private void sendReleaseFiles(Peer peer,String body) throws IOException {
        deliverRelease(peer,body,null);
    }
    private static final class PendingRelease {
        String key,deviceId,fingerprint,body;
        Peer peerHint;
        long createdAt,lastAttempt;
        int attempts;
        boolean done;
        final AtomicBoolean sending=new AtomicBoolean(),transmitting=new AtomicBoolean();
    }
    private final Map<String,PendingRelease> pendingReleases=new LinkedHashMap<>();
    private static final int[] RELEASE_RETRY_SECONDS={2,4,8,15};
    private void removeReleases(java.util.function.Predicate<PendingRelease> remove) {
        synchronized(gate) {
            Iterator<PendingRelease> values=pendingReleases.values().iterator();
            while(values.hasNext()) {PendingRelease item=values.next();if(remove.test(item)){item.done=true;values.remove();}}
        }
    }
    private Peer releaseTarget(PendingRelease item,boolean allowHint) {
        Peer target=null;
        for(Peer peer:peers.values())if(peer.online&&item.deviceId.equals(peer.deviceId)&&item.fingerprint.equals(peer.fingerprint)){target=peer;break;}
        if(target==null&&allowHint)target=item.peerHint;
        if(target==null||!routeAllowed(target.endpoint.getAddress()))return null;
        Peer snapshot=new Peer(target.endpoint,target.login,target.host,target.name,target.group);
        snapshot.deviceId=item.deviceId;snapshot.fingerprint=item.fingerprint;return snapshot;
    }
    private void queueRelease(Peer peer,String body) {
        PendingRelease item;Peer target;
        synchronized(gate) {
            if(closed||security==null||!security.isTrusted(peer.deviceId,peer.fingerprint))return;
            removeReleases(value->System.nanoTime()-value.createdAt>=TimeUnit.MINUTES.toNanos(10));
            String key=peer.deviceId+":"+peer.fingerprint+":"+body;
            if(pendingReleases.containsKey(key))return;
            if(pendingReleases.size()>=1024) {
                PendingRelease stored=pendingReleases.values().stream().filter(value->value.body.startsWith("stored:")).findFirst().orElse(null);
                if(stored==null&&body.startsWith("stored:"))return;
                PendingRelease oldest=stored!=null?stored:pendingReleases.values().iterator().next();removeReleases(value->value==oldest);
            }
            item=new PendingRelease();item.key=key;item.deviceId=peer.deviceId;item.fingerprint=peer.fingerprint;item.body=body;item.createdAt=System.nanoTime();
            if(peer.endpoint!=null)item.peerHint=new Peer(peer.endpoint,peer.login,peer.host,peer.name,peer.group);
            pendingReleases.put(key,item);target=releaseTarget(item,true);
        }
        if(target!=null)attemptRelease(item,target);
        else if(Character.isDigit(body.charAt(0)))listener.error("已本地拒收，待网络恢复后自动同步给对方");
        try {timer.schedule(()->{Peer latest;synchronized(gate){latest=releaseTarget(item,false);if(item.done)return;}if(latest!=null)scheduleSync(latest);},300,TimeUnit.MILLISECONDS);}
        catch(RejectedExecutionException ignored){ }
    }
    private void retryReleases() {
        synchronized(gate) {
            removeReleases(item->System.nanoTime()-item.createdAt>=TimeUnit.MINUTES.toNanos(10)||!security.isTrusted(item.deviceId,item.fingerprint));
            for(PendingRelease item:new ArrayList<>(pendingReleases.values())) {
                if(item.done||item.sending.get()||item.attempts>=5||item.attempts>0&&System.nanoTime()-item.lastAttempt<
                    TimeUnit.SECONDS.toNanos(RELEASE_RETRY_SECONDS[item.attempts-1]))continue;
                Peer target=releaseTarget(item,false);if(target!=null)attemptRelease(item,target);
            }
        }
    }
    private void attemptRelease(PendingRelease item,Peer peer) {
        synchronized(gate){if(closed||item.done||!item.sending.compareAndSet(false,true))return;item.attempts++;item.lastAttempt=System.nanoTime();}
        try {fileWorkers.execute(()->{
            try {deliverRelease(peer,item.body,item);}
            catch(IOException|RuntimeException failure){if(item.attempts==1&&Character.isDigit(item.body.charAt(0)))listener.error("已本地拒收，待网络恢复后自动同步给对方");}
            finally {item.sending.set(false);}
        });}catch(RejectedExecutionException ignored){item.sending.set(false);}
    }
    private void deliverRelease(Peer peer,String body,PendingRelease item)throws IOException {
        requireSecurePeer(peer);
        synchronized(gate){if(closed||!security.isTrusted(peer.deviceId,peer.fingerprint)||item!=null&&item.done)return;}
        Socket raw=null;boolean claimed=false;
        java.util.concurrent.atomic.AtomicReference<ScheduledFuture<?>> deadline=new java.util.concurrent.atomic.AtomicReference<>();
        try {
            // 拨号与握手不占投递权；S 通道无需等直连失败，整个直连尝试限 3 秒。
            raw=secureConnect(peer.endpoint,s->{
                connectionFingerprints.put(s,peer.fingerprint);
                ScheduledFuture<?> previous=deadline.getAndSet(timer.schedule(()->closeSocket(s),3,TimeUnit.SECONDS));
                if(previous!=null)previous.cancel(false);
            });
            try(SSLSocket tls=authenticatedClient(raw,peer.fingerprint)) {
                Protocol.Packet remote=authenticateSecureClient(tls,peer.deviceId,peer.fingerprint,peer.name);
                synchronized(gate) {
                    if(closed||!security.isTrusted(peer.deviceId,peer.fingerprint)||item!=null&&(item.done||!item.transmitting.compareAndSet(false,true)))return;
                    claimed=item!=null;
                }
                SecureIdentity.writeText(tls.getOutputStream(),"M\n"+port);SecureIdentity.writeFrame(tls.getOutputStream(),encode(Protocol.RELEASE,body,null));
                if(!"OK".equals(SecureIdentity.readText(tls.getInputStream(),16)))throw new IOException("文件通知未送达");
                if(item!=null)removeReleases(value->value==item);
                upsertPeer(remote,peer.endpoint,true);
            }
        } finally {
            ScheduledFuture<?> scheduled=deadline.get();if(scheduled!=null)scheduled.cancel(false);
            if(claimed)item.transmitting.set(false);
            if(raw!=null){closeSocket(raw);releaseConnection(raw);}
        }
    }
    private void syncReleases(SSLSocket socket,String deviceId,String fingerprint)throws IOException {
        List<PendingRelease> due=new ArrayList<>();
        synchronized(gate) {
            removeReleases(item->System.nanoTime()-item.createdAt>=TimeUnit.MINUTES.toNanos(10));
            for(PendingRelease item:pendingReleases.values())if(deviceId.equals(item.deviceId)&&fingerprint.equals(item.fingerprint))due.add(item);
        }
        for(PendingRelease item:due) {
            synchronized(gate){if(item.done||!security.isTrusted(deviceId,fingerprint)||!item.transmitting.compareAndSet(false,true))continue;}
            try {
                SecureIdentity.writeText(socket.getOutputStream(),"M");SecureIdentity.writeFrame(socket.getOutputStream(),encode(Protocol.RELEASE,item.body,null));
                if(!"OK".equals(SecureIdentity.readText(socket.getInputStream(),16)))throw new IOException("文件通知同步未确认");
                removeReleases(value->value==item);
            } finally {item.transmitting.set(false);}
        }
    }
    public void reject(Peer peer,long packet) throws IOException {requireSecurePeer(peer);queueRelease(peer,Long.toString(packet));}
    public boolean offering(String peer,long packet,long file) {
        synchronized(gate) {Offer offer=offers.get(packet+":"+file);return !closed&&offer!=null&&offer.peer.id().equals(peer)&&offer.expires>=System.nanoTime();}
    }
    public void revokeOffers() throws IOException {
        List<Offer> revoked;
        synchronized(StoredOffers.writer){synchronized(gate) {
            // 已接入的文件连接可能正在读副本，不能先删文件再中断对端。
            if(!connections.isEmpty()) throw new IOException("仍有文件连接，请待传输结束后清理发送缓存");
        }saveOffers(Collections.emptyMap());
        synchronized(gate){revoked=new ArrayList<>(offers.values());for(Offer offer:revoked)offer.canceled=true;offers.clear();}}
        for(Offer offer:revoked)endOffer(offer,"邀请已撤销");
    }
    public boolean isOffered(File file) {
        synchronized(gate) { for(Offer offer:offers.values()) if(file.equals(offer.file)&&offer.expires>=System.nanoTime()) return true; return false; }
    }
    private static final Set<String> receivingPaths=new HashSet<>();
    private static final Set<File> activePartials=new HashSet<>();
    public static void cleanExpiredPartial(File part,long cutoff)throws IOException {
        synchronized(receivingPaths){if(!activePartials.contains(part.getAbsoluteFile())&&part.lastModified()<cutoff)Files.deleteIfExists(part.toPath());}
    }
    public static void discardPartial(Peer peer,long packet,Protocol.Attachment file,File destination)throws IOException {
        String key=destination.getCanonicalPath();
        synchronized(receivingPaths){
            if(receivingPaths.contains(key))throw new IOException("接收任务尚未释放断点");
            Files.deleteIfExists(partialFile(peer,packet,file,destination).toPath());
            if(peer.host!=null&&!peer.host.isEmpty()){File legacy=legacyPartial(peer,packet,file,destination);if(Files.isRegularFile(legacy.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))Files.deleteIfExists(legacy.toPath());}
        }
    }
    public void receiveFile(Peer peer,long packet,Protocol.Attachment file,File destination,Transfer transfer,Progress progress) throws IOException {
        requireSecurePeer(peer.deviceId,peer.fingerprint);
        String key=destination.getCanonicalPath();
        File part=partialFile(peer,packet,file,destination).getAbsoluteFile(),legacy=legacyPartial(peer,packet,file,destination).getAbsoluteFile();
        synchronized(receivingPaths) { if(!receivingPaths.add(key)) throw new IOException("同一目标正在接收，请等待当前任务完成");activePartials.add(part);activePartials.add(legacy); }
        // 文件锁在关闭后才能移动；目标锁必须覆盖最终提交，避免两个任务在这个间隙串用断点。
        try {
            receiveSecureFile(peer,packet,file,destination,transfer,progress);
        }
        finally { synchronized(receivingPaths) { receivingPaths.remove(key);activePartials.remove(part);activePartials.remove(legacy); } }
    }
    public static File partialFile(Peer peer,long packet,Protocol.Attachment file,File destination) {
        String identity=(peer.deviceId!=null?peer.deviceId:peer.id())+"\n"+peer.fingerprint+"\n"+packet+"\n"+file.id+"\n"+file.size+"\n"+file.sha256+"\n"+destination.getAbsolutePath();
        return new File(destination.getAbsoluteFile().getParentFile(),".feiq-"+SecureIdentity.hash(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8))+".part");
    }
    private static File legacyPartial(Peer peer,long packet,Protocol.Attachment file,File destination) {
        String identity=peer.id()+"\n"+peer.host+"\n"+packet+"\n"+file.id+"\n"+file.name+"\n"+file.size+"\n"+file.modified;
        return new File(destination.getPath()+"."+SecureIdentity.hash(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8))+".part");
    }
    private static File resolvePartial(Peer peer,long packet,Protocol.Attachment file,File destination)throws IOException {
        File part=partialFile(peer,packet,file,destination);
        if(!part.exists()&&peer.host!=null&&!peer.host.isEmpty()) {
            File legacy=legacyPartial(peer,packet,file,destination);
            if(Files.isRegularFile(legacy.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))Files.move(legacy.toPath(),part.toPath());
        }
        return part;
    }
    public static long partialLength(Peer peer,long packet,Protocol.Attachment file,File destination)throws IOException {
        synchronized(receivingPaths) {
            if(receivingPaths.contains(destination.getCanonicalPath()))return partialFile(peer,packet,file,destination).length();
            return resolvePartial(peer,packet,file,destination).length();
        }
    }
    public static long availableSpace(File directory) { return Math.max(0,directory.getUsableSpace()-16L*1024*1024); }
    public static void requireSpace(File directory,long extra) throws IOException {
        if(extra<0 || extra>availableSpace(directory)) throw new IOException("存储空间不足（保留 16 MiB 安全余量），请清理文件或更换存储位置");
    }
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
            connections.clear();connectionFingerprints.clear(); probeSockets.clear(); pendingTcpTargets.clear(); offers.clear();
            removeReleases(item->true);
            for (Pending p:pending.values()) { p.message.state="已断开，未确认送达"; listener.message(p.peer,p.message.copy(),true); } pending.clear();
        }}
        timer.shutdownNow(); fileWorkers.shutdownNow(); probeWorkers.shutdownNow();idleSyncWorkers.shutdownNow();
        if(security!=null)security.removeRevocationObserver(transportRevoked);
    }
}
