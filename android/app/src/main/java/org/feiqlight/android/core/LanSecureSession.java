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
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLSocket;
import org.feiqlight.android.core.LanNode.*;
import org.feiqlight.android.core.LanReleaseQueue.PendingRelease;

/** 已认证连接上的操作分派、消息投递和对端同步。 */
final class LanSecureSession {
    private final LanNode node;
    final AtomicReference<Runnable> scannedPairingCompleted = new AtomicReference<>();

    LanSecureSession(LanNode node) { this.node=node; }

    boolean hasPendingFor(String targetDeviceId,String targetFingerprint) {
        if(targetDeviceId==null||targetFingerprint==null)return false;
        synchronized(node.gate) {
            for(Pending item:node.pending.values())if(!item.requireTrust&&!item.delivered&&!item.canceled&&targetDeviceId.equals(item.deviceId)&&targetFingerprint.equals(item.fingerprint))return true;
            for(PendingDownload pd:node.pendingDownloads)if(!pd.requireTrust&&!pd.claimed.get()&&targetDeviceId.equals(pd.deviceId)&&targetFingerprint.equals(pd.fingerprint))return true;
            return false;
        }
    }

    static boolean idleSyncDue(Peer peer,long now) {
        if(peer.nextSync==null)peer.nextSync=now+TimeUnit.SECONDS.toNanos((peer.deviceId.hashCode()&Integer.MAX_VALUE)%3);
        return now-peer.nextSync>=0;
    }

    void scheduleSync(Peer peer) {scheduleSync(peer,false);}

    void scheduleSync(Peer peer,boolean movedCandidate) {
        scheduleSync(peer, movedCandidate, false, node.transportEpoch());
    }

    void scheduleSync(Peer peer, boolean movedCandidate, boolean idle, int epoch) {
        if(node.closed||!node.started||node.security==null||peer==null||peer.deviceId==null||peer.fingerprint==null)return;
        String key=movedCandidate?peer.deviceId+":candidate":peer.deviceId;
        synchronized (node.gate) {
            if (epoch != node.transportEpoch || node.activeSyncPeers.contains(key)) return;
            if (!(idle ? node.queuedIdleSync : node.activeSyncPeers).add(key)) return;
        }
        try {
            (idle?node.idleSyncWorkers:node.urgentSyncWorkers).execute(()->{
                boolean claimed=!idle;
                try {
                    synchronized(node.gate){if(node.closed||node.transportEpoch!=epoch)return;
                        if(idle){if(!peer.online||!idleSyncDue(peer,System.nanoTime())||!node.activeSyncPeers.add(key))return;claimed=true;}
                        if(!movedCandidate)for(Peer known:node.peers.values())if(peer.deviceId.equals(known.deviceId)&&known.endpoint.equals(peer.endpoint)){
                            known.nextSync=System.nanoTime()+TimeUnit.SECONDS.toNanos(known.nextSync!=null?3:1+(peer.deviceId.hashCode()&Integer.MAX_VALUE)%3);break;}
                    }
                    syncPeer(peer, epoch);
                } finally {synchronized(node.gate){if(claimed)node.activeSyncPeers.remove(key);if(idle)node.queuedIdleSync.remove(key);}}
            });
        } catch(RejectedExecutionException e) {
            synchronized(node.gate){(idle?node.queuedIdleSync:node.activeSyncPeers).remove(key);}
        }
    }

    void syncPeer(Peer peer, int epoch) {
        if(node.closed||!node.started||node.security==null||peer.deviceId==null||peer.fingerprint==null)return;
        InetSocketAddress target=peer.endpoint;
        if(node.loopback&&!target.getAddress().isLoopbackAddress())return;
        try {if(!node.loopback&&node.socketBinding!=null&&!node.socketBinding.allows(target.getAddress()))return;}
        catch(IOException ignored){return;}
        Socket raw=new Socket(Proxy.NO_PROXY);
        synchronized(node.gate){
            if (epoch != node.transportEpoch || !node.registerConnection(raw, ConnectionClass.CONTROL, true)) {
                LanNode.closeSocket(raw);
                return;
            }
            node.probeSockets.add(raw);
            node.connectionFingerprints.put(raw,peer.fingerprint);
        }
        try {
            raw=node.connectSocket(raw,target,node.probeSockets,null,(active,endpoint)->active.connect(endpoint,2500));
            Socket active=raw;active.setSoTimeout(5000);
            active.getOutputStream().write(new byte[]{'F','Q','2','\n'});
            try(SSLSocket socket=authenticatedClient(active,peer.fingerprint)) {
                socket.setSoTimeout(15000);
                Protocol.Packet remote=authenticateSecureClient(socket,peer.deviceId,peer.fingerprint,peer.name,true);
                SecureIdentity.writeText(socket.getOutputStream(),"S\n"+node.port);
                SecureIdentity.writeFrame(socket.getOutputStream(),secureSyncHello());
                String candidateAvatar=peer.avatar;
                if(candidateAvatar!=null&&remote.avatarDigest!=null&&remote.avatarDigest.equals(SecureIdentity.hash(candidateAvatar.getBytes(java.nio.charset.StandardCharsets.UTF_8))))remote.avatar=candidateAvatar;
                Peer verified = node.discovery.upsertPeer(remote, target, true, epoch);
                if (verified == null) return;
                while(!node.closed) {
                    String cmd=SecureIdentity.readText(socket.getInputStream(),1024);
                    if("OK".equals(cmd))break;
                    if("M".equals(cmd)) {
                        Protocol.Packet msg=Protocol.parse(SecureIdentity.readFrame(socket.getInputStream(),60000));
                        if(msg==null||!peer.deviceId.equals(msg.deviceId)||!peer.fingerprint.equals(msg.fingerprint)||(msg.mode()!=Protocol.MESSAGE
                            &&msg.mode()!=Protocol.RELEASE))throw new IOException("同步消息无效");
                        node.discovery.handle(msg, target, true, epoch);
                        SecureIdentity.writeText(socket.getOutputStream(),"OK");
                    } else if(cmd.startsWith("D\n")) {
                        String[] f=cmd.substring(2).split(":");
                        if(f.length>=3) {
                            long number=Long.parseLong(f[0],16),id=Long.parseLong(f[1],16),offset=Long.parseLong(f[2],16);
                            try {
                                node.fileWorkers.execute(() -> node.fileTransfer.pushSecureFile(verified, number, id, offset, epoch));
                            } catch (RejectedExecutionException ignored) { }
                        }
                    } else if(cmd.startsWith("R\n")) {
                        String[] fields=cmd.substring(2).split(":");if(fields.length!=2||Protocol.normalizeDeviceId(fields[0])==null)throw new IOException("回连请求无效");
                        String ticket = fields[0], key = peer.deviceId + ":" + ticket;
                        int servicePort = Integer.parseInt(fields[1]);
                        synchronized (node.gate) {
                            if (epoch != node.transportEpoch) return;
                            if (node.activeReverseRequests.size() >= 8 || !node.activeReverseRequests.add(key)) continue;
                        }
                        try{
                            (servicePort==node.port?node.controlWorkers:node.fileWorkers).execute(()->{
                                try{
                                    node.serveReverse(target,servicePort,ticket,peer.deviceId,peer.fingerprint,epoch);
                                }
                                finally{
                                    synchronized(node.gate){
                                        node.activeReverseRequests.remove(key);
                                    }
                                }
                            });
                        }
                        catch(RejectedExecutionException e){synchronized(node.gate){node.activeReverseRequests.remove(key);}}
                    } else throw new IOException("未知同步响应");
                }
            }
        } catch(IOException|RuntimeException ignored) { }
        finally {LanNode.closeSocket(raw);node.releaseConnection(raw);}
    }

    SSLSocket authenticatedClient(Socket raw,String fingerprint)throws IOException {
        synchronized(node.gate){node.connectionFingerprints.put(raw,fingerprint);}
        return node.security.client(raw,fingerprint);
    }

    void schedulePending() {
        synchronized(node.gate) {
            if(node.closed)return;
            List<Pending> due=new ArrayList<>(node.pending.values());due.sort(Comparator.comparingLong(item->item.message.number));
            for(Pending item:due) {
                if(node.outgoingActive>=6)break;
                long delay=item.localDeferred?TimeUnit.MILLISECONDS.toNanos(100):TimeUnit.SECONDS.toNanos(2);
                if(item.canceled||item.delivered||item.sending.get()||item.transmitting.get()||item.attempts>=4
                    ||(item.attempts>0||item.localDeferred)&&System.nanoTime()-item.last<delay)continue;
                String key=item.deviceId==null?item.endpoint.toString():item.deviceId;int count=node.outgoingPeers.getOrDefault(key,0);if(count>=2)continue;
                item.sending.set(true);node.outgoingActive++;node.outgoingPeers.put(key,count+1);
                int epoch = node.transportEpoch;
                try { node.messageWorkers.execute(() -> sendSecurePending(item, epoch)); }
                catch(RejectedExecutionException stopped){item.sending.set(false);node.outgoingActive--;if(count==0)node.outgoingPeers.remove(key);else node.outgoingPeers.put(key,count);}
            }
        }
    }
    void sendSecurePending(Pending item, int epoch) {
        item.attemptStarted=System.nanoTime();
        item.directFailed=false;
        Socket raw=null;
        ScheduledFuture<?> nudge=null;
        try {
            if (item.delivered || item.canceled || epoch != node.transportEpoch()) return;
            nudge=node.timer.schedule(()->{
                if (!item.delivered && !item.canceled && item.connectingSocket != null && !node.closed
                        && epoch == node.transportEpoch()) {
                    try{node.send(node.encode(Protocol.ENTRY|Protocol.CAP_UTF8|Protocol.FILE,Protocol.field(node.nickname),Protocol.field(node.group)),item.endpoint);}catch(IOException ignored){}
                }
            },150,TimeUnit.MILLISECONDS);
            raw=node.secureConnect(item.endpoint,s->{
                synchronized(node.gate){
                    if (item.canceled || item.delivered || epoch != node.transportEpoch) {
                        LanNode.closeSocket(s);
                        throw new UncheckedIOException(new IOException("已取消发送"));
                    }
                    // 同轮换源重拨会再次登记 socket，只扣一次发送额度。
                    if (item.connectingSocket == null) item.attempts++;
                    item.localDeferred = false;
                    item.connectingSocket = s;
                    node.connectionFingerprints.put(s,item.fingerprint);
                }
            });
            if(item.delivered||item.canceled)return;
            try(SSLSocket socket=authenticatedClient(raw,item.fingerprint)) {
                socket.setSoTimeout(45000);
                Protocol.Packet remote=authenticateSecureClient(socket,item.deviceId,item.fingerprint,item.peer.name,false,item.requireTrust);
                if(item.delivered||item.canceled||!item.transmitting.compareAndSet(false,true))return;
                try {
                    if(item.delivered||item.canceled)return;
                    synchronized(node.gate){if(item.canceled||item.delivered||node.pending.get(item.message.number)!=item)return;}
                    SecureIdentity.writeText(socket.getOutputStream(),"M\n"+node.port);SecureIdentity.writeFrame(socket.getOutputStream(),item.bytes);
                    if(!"OK".equals(SecureIdentity.readText(socket.getInputStream(),1024)))throw new IOException("对方未接受消息或未完成配对");
                    synchronized(node.gate){
                        if(item.canceled||node.pending.get(item.message.number)!=item)return;
                        item.delivered=true;
                        SendRetry.STOPPED.set(item.message, "已送达");
                        for(Offer offer:node.offers.values())if(offer.packet==item.message.number&&offer.peer.id().equals(item.peer.id()))offer.message=item.message;
                        node.pending.remove(item.message.number);
                    }
                    node.discovery.upsertPeer(remote, item.endpoint, true, epoch);
                    node.listener.message(item.peer,item.message.copy(),true);
                    if (!item.message.files.isEmpty()) scheduleAttachmentSync(item.peer, epoch);
                } finally {
                    item.transmitting.set(false);
                }
            }
        } catch(ConnectionCapacityException full) {
            item.localDeferred=true;
        } catch(IOException|RuntimeException e) {
            if(e instanceof UncheckedIOException&&item.canceled)return;
            synchronized (node.gate) {
                if (item.delivered || item.canceled || node.pending.get(item.message.number) != item) return;
                // 地址或路由校验可在登记 socket 前失败。本地额度暂满由上一个分支单独处理。
                if (item.connectingSocket == null) item.attempts++;
                item.localDeferred = false;
                item.directFailed = true;
            }
            if(e instanceof SecureIdentity.TrustException){
                synchronized(node.gate){
                    if(item.canceled||item.delivered||node.pending.get(item.message.number)!=item)return;
                    node.pending.remove(item.message.number);
                    SendRetry.MANUAL.set(item.message, "设备身份核对未通过，未确认送达");
                }
                node.listener.message(item.peer,item.message.copy(),true);
            }
            else if(node.heartbeatRetry>=TimeUnit.SECONDS.toNanos(1)&&!node.closed) {
                long waitUntil=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(2200);
                while(!item.delivered&&!item.canceled&&!node.closed&&System.nanoTime()<waitUntil) {
                    try{Thread.sleep(50);}catch(InterruptedException ie){Thread.currentThread().interrupt();break;}
                }
                if(item.delivered||item.canceled)return;
            }
            if (!node.closed && epoch == node.transportEpoch() && !item.delivered && !item.canceled
                    && item.message.textRecipient == null)
                node.listener.error("加密发送未完成：" + e.getMessage());
        } finally {
            if(nudge!=null)nudge.cancel(false);
            if(raw!=null){LanNode.closeSocket(raw);node.releaseConnection(raw);}
            synchronized(node.gate){
                item.connectingSocket=null;item.last=System.nanoTime();item.sending.set(false);node.outgoingActive--;
                String key=item.deviceId==null?item.endpoint.toString():item.deviceId;int count=node.outgoingPeers.get(key)-1;
                if(count==0)node.outgoingPeers.remove(key);else node.outgoingPeers.put(key,count);
            }
            schedulePending();
        }
    }

    private void scheduleAttachmentSync(Peer peer, int epoch) {
        node.offerStore.scheduleDeliverySnapshot();
        if (node.closed) return;
        Runnable sync = () -> scheduleSync(peer, false, false, epoch);
        try {
            node.timer.schedule(sync, 300, TimeUnit.MILLISECONDS);
            node.timer.schedule(sync, 1200, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) { }
    }

    boolean serveSecure(Socket client)throws IOException {
        // 配对确认期间可能重新打开二维码，当前请求只能通知原来的窗口。
        Runnable pairingCompleted = scannedPairingCompleted.get();
        int epoch = node.transportEpoch();
        boolean handedOff=false;
        SSLSocket socket=node.security.server(client,true);try {
            synchronized(node.gate){node.connectionFingerprints.put(client,SecureIdentity.remoteFingerprint(socket));}
            socket.setSoTimeout(45000);Protocol.Packet identity=authenticateSecureServer(socket);if(identity==null)return false;
            RequestInput input=new RequestInput(socket);
            input.begin(5000);
            String[] header=SecureIdentity.readText(input,128).split("\\n",-1);
            if(header.length!=2)throw new IOException("安全报文无效");
            int senderPort=Integer.parseInt(header[1]);
            if(senderPort<1024||senderPort>65535)throw new IOException("安全端口无效");
            if("C".equals(header[0])){SecureIdentity.writeText(socket.getOutputStream(),LanClipboard.receive(node,identity,input));return false;}
            if("I".equals(header[0])) {
                SecureIdentity.writeText(socket.getOutputStream(),node.moveConnection(client,ConnectionClass.DATA)?LanClipboard.receiveImage(node,identity,input,socket.getOutputStream()):"BUSY");
                return false;
            }
            Protocol.Packet packet=Protocol.parse(SecureIdentity.readFrame(input,60000));
            if(packet==null||!identity.deviceId.equals(packet.deviceId)||!identity.login.equals(packet.login))throw new IOException("安全报文无效");
            String fingerprint=SecureIdentity.remoteFingerprint(socket);
            if(!fingerprint.equals(packet.fingerprint))throw new IOException("报文身份与证书不一致");
            socket.setSoTimeout(45000);InetSocketAddress endpoint=new InetSocketAddress(socket.getInetAddress(),senderPort);
            if ("M".equals(header[0]) && (packet.mode() == Protocol.MESSAGE || packet.mode() == Protocol.RELEASE)) {
                node.discovery.handle(packet, endpoint, true, epoch);
                SecureIdentity.writeText(socket.getOutputStream(), "OK");
                return false;
            }
            if ("V".equals(header[0]) && packet.mode() == Protocol.ENTRY) {
                Peer verified = node.discovery.verifyInEpoch(packet, endpoint, epoch);
                SecureIdentity.writeText(socket.getOutputStream(), "OK");
                if (identity.scannedPairing && verified != null && pairingCompleted != null) pairingCompleted.run();
                return false;
            }
            if("S".equals(header[0])&&(packet.mode()==Protocol.ENTRY||packet.mode()==Protocol.ABSENCE)) {
                    node.discovery.verifyInEpoch(packet, endpoint, epoch);
                    long waitNs=0;
                    synchronized(node.gate) {
                        long now=System.nanoTime();
                        for(Pending item:node.pending.values())if(!item.delivered&&!item.canceled&&packet.deviceId.equals(item.deviceId)&&fingerprint.equals(item.fingerprint)
                            &&!item.directFailed){
                            long rem=TimeUnit.MILLISECONDS.toNanos(120)-(now-item.attemptStarted);
                            if(rem>waitNs)waitNs=rem;
                        }
                        for(PendingDownload pd:node.pendingDownloads)if(!pd.claimed.get()&&packet.deviceId.equals(pd.deviceId)&&fingerprint.equals(pd.fingerprint)
                            &&!pd.directFailed){
                            long rem=TimeUnit.MILLISECONDS.toNanos(600)-(now-pd.createdAt);
                            if(rem>waitNs)waitNs=rem;
                        }
                    }
                    synchronized(node.gate){for(PendingRelease item:node.pendingReleases.values())if(packet.deviceId.equals(item.deviceId)&&fingerprint.equals(item.fingerprint)){waitNs=0;break;}}
                    if(waitNs>0)try{Thread.sleep(TimeUnit.NANOSECONDS.toMillis(waitNs)+5);}catch(InterruptedException e){Thread.currentThread().interrupt();}
                    List<Pending> due=new ArrayList<>();
                    synchronized(node.gate) {
                        for(Pending item:node.pending.values())if(!item.delivered&&!item.canceled&&packet.deviceId.equals(item.deviceId)&&fingerprint.equals(item.fingerprint))due.add(item);
                    }
                    due.sort(Comparator.comparingLong(a->a.message.number));
                    for(Pending item:due) {
                        // 逐条占用发送权，前一条中断时后续消息仍能重试。
                        if(!item.transmitting.compareAndSet(false,true))continue;
                        try {
                            synchronized(node.gate){if(item.delivered||item.canceled||node.pending.get(item.message.number)!=item||!node.security.isTrusted(item.deviceId,item.fingerprint))continue;}
                            synchronized(node.gate){if(item.delivered||item.canceled||node.pending.get(item.message.number)!=item)continue;}
                            SecureIdentity.writeText(socket.getOutputStream(),"M");
                            SecureIdentity.writeFrame(socket.getOutputStream(),item.bytes);
                            if("OK".equals(SecureIdentity.readText(socket.getInputStream(),1024))) {
                                Socket connecting;boolean delivered=false;
                                synchronized(node.gate){
                                    if(!item.canceled&&node.pending.get(item.message.number)==item){
                                        item.delivered=true;
                                        SendRetry.STOPPED.set(item.message, "已送达");
                                        for(Offer offer:node.offers.values())if(offer.packet==item.message.number
                                            &&offer.peer.id().equals(item.peer.id()))offer.message=item.message;
                                        connecting=item.connectingSocket;
                                        item.connectingSocket=null;
                                        node.pending.remove(item.message.number);
                                        delivered=true;
                                    }
                                    else connecting=null;
                                }
                                if(connecting!=null)try{connecting.close();}catch(IOException ignored){}
                                if(!delivered)continue;
                                node.listener.message(item.peer,item.message.copy(),true);
                                if (!item.message.files.isEmpty()) scheduleAttachmentSync(item.peer, epoch);
                            }
                        } finally {
                            item.last=System.nanoTime();
                            item.transmitting.set(false);
                        }
                    }
                    List<PendingDownload> pulls=new ArrayList<>();
                    node.releaseQueue.syncReleases(socket,packet.deviceId,fingerprint);
                    synchronized(node.gate) {
                        for(PendingDownload pd:node.pendingDownloads)if(!pd.claimed.get()&&packet.deviceId.equals(pd.deviceId)&&fingerprint.equals(pd.fingerprint))pulls.add(pd);
                    }
                    for(PendingDownload pd:pulls) {
                        SecureIdentity.writeText(socket.getOutputStream(),"D\n"+Long.toHexString(pd.packet)+":"+Long.toHexString(pd.fileId)+":"+Long.toHexString(pd.offset));
                    }
                    if(packet.reverseConnections){
                        Map<String,ReverseRequest> requests=new LinkedHashMap<>();
                        synchronized(node.gate){
                            for(Map.Entry<String,ReverseRequest> entry:node.reverseRequests.entrySet())if(packet.deviceId.equals(entry.getValue().deviceId)
                                &&fingerprint.equals(entry.getValue().fingerprint))requests.put(entry.getKey(),entry.getValue());
                        }
                        for(Map.Entry<String,ReverseRequest> entry:requests.entrySet())SecureIdentity.writeText(socket.getOutputStream(),"R\n"+entry.getKey()+":"+entry.getValue().port);}
                    SecureIdentity.writeText(socket.getOutputStream(),"OK");
                    return false;
            }
            if("P".equals(header[0])&&packet.mode()==Protocol.GET_FILE) {
                node.discovery.verifyInEpoch(identity, endpoint, epoch);
                String[] fields=packet.body.split(":");if(fields.length<3)throw new IOException("文件请求无效");
                long number=Long.parseLong(fields[0],16),id=Long.parseLong(fields[1],16),offset=Long.parseLong(fields[2],16);
                PendingDownload match=null;Socket direct=null;
                synchronized(node.gate) {
                    for(PendingDownload pd:node.pendingDownloads) {
                        if(packet.deviceId.equals(pd.deviceId)&&fingerprint.equals(pd.fingerprint)&&pd.packet==number&&pd.fileId==id&&pd.offset==offset&&pd.claimed.compareAndSet(false,true)) {
                            if(pd.directSocket!=null){LanNode.closeSocket(pd.directSocket);node.releaseConnection(pd.directSocket);}
                            if(!node.moveConnection(client,ConnectionClass.DATA)){pd.claimed.set(false);return false;}
                            match=pd;node.pendingDownloads.remove(pd);pd.pushedClient=client;pd.pushedSocket=socket;direct=pd.directSocket;pd.ready.countDown();break;
                        }
                    }
                }
                if(match==null)return false;
                handedOff=true;
                if(direct!=null)try{direct.close();}catch(IOException ignored){}
                return true;
            }
            if(!"F".equals(header[0])||packet.mode()!=Protocol.GET_FILE)throw new IOException("未知安全操作");
            if(!node.moveConnection(client,ConnectionClass.DATA))return false;
            node.discovery.verifyInEpoch(identity, endpoint, epoch);
            node.fileWorkers.execute(()->{
                try{serveFiles(client,socket,identity,packet,input,senderPort,fingerprint);}
                catch(IOException|RuntimeException failure){if(!node.closed&&!(failure instanceof EOFException||failure instanceof SocketException))node.listener.error("文件连接未完成："+failure.getMessage());}
                finally{LanNode.closeSocket(socket);LanNode.closeSocket(client);node.releaseConnection(client);}
            });
            handedOff=true;return true;
        }finally{if(!handedOff)socket.close();}
    }
    private void serveFiles(Socket client,SSLSocket socket,Protocol.Packet identity,Protocol.Packet packet,RequestInput input,int senderPort,String fingerprint)throws IOException {
            if(identity.batchFiles)synchronized(node.gate){node.fileBatchPeers.put(client,identity.deviceId);}
            try {
                int limit=identity.batchFiles?LanNode.BATCH_FILE_LIMIT:1;
                for(int index=0;index<limit;index++) {
                    if(!node.security.isTrusted(identity.deviceId,fingerprint))throw new IOException("设备信任已撤销");
                    String[] fields=packet.body.split(":");
                    if(fields.length<3)throw new IOException("文件请求无效");
                    long number=Long.parseLong(fields[0],16),offset=Long.parseLong(fields[2],16),id=Long.parseLong(fields[1],16);
                    if(number<0||offset<0||id<0||id>Integer.MAX_VALUE)throw new IOException("文件请求无效");
                    socket.setSoTimeout(45000);
                    node.fileTransfer.streamOffer(socket,number+":"+id,offer->Objects.equals(offer.deviceId,identity.deviceId)&&fingerprint.equals(offer.fingerprint)&&offset<=offer.size,offset);
                    if(!identity.batchFiles)break;
                    SecureIdentity.writeText(socket.getOutputStream(),index+1==limit?"DONE":"NEXT");
                    if(index+1==limit)break;
                    input.begin(LanNode.BATCH_REQUEST_MILLISECONDS);
                    String[] header;
                    try{header=SecureIdentity.readText(input,128).split("\\n",-1);}
                    catch(EOFException|SocketTimeoutException idle){return;}
                    packet=Protocol.parse(SecureIdentity.readFrame(input,60000));
                    if(header.length!=2||!"F".equals(header[0])||Integer.parseInt(header[1])!=senderPort||packet==null||packet.mode()!=Protocol.GET_FILE||
                        !identity.deviceId.equals(packet.deviceId)||!identity.login.equals(packet.login)||!fingerprint.equals(packet.fingerprint))throw new IOException("批量文件报文身份或边界无效");
                }
            } finally {
                LanNode.closeSocket(socket);LanNode.closeSocket(client);node.releaseConnection(client);
                synchronized(node.gate){node.fileBatchPeers.remove(client);}
                if(identity.batchFiles)node.offerStore.flushOfferCompletions();
            }
    }

    byte[] secureHello(){
        byte[] hello = Protocol.encode(0, node.login, node.host, Protocol.ENTRY | Protocol.UTF8,
                Protocol.field(node.nickname), Protocol.field(node.group), node.deviceId, null,
                node.security.fingerprint);
        byte[] suffix = ("FQBATCH=1\0FQCLIPIMG=1\0FQCLIPREASON=1\0FQAVH="
                + SecureIdentity.hash(node.avatar.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "\0")
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] result = Arrays.copyOf(hello, hello.length + suffix.length);
        System.arraycopy(suffix, 0, result, hello.length, suffix.length);
        return result;
    }

    byte[] secureSyncHello(){
        byte[] hello = Protocol.encode(0, node.login, node.host, Protocol.ABSENCE | Protocol.UTF8,
                Protocol.field(node.nickname), Protocol.field(node.group), node.deviceId, null,
                node.security.fingerprint);
        byte[] suffix = ("FQREV=1\0FQCLIPIMG=1\0FQCLIPREASON=1\0FQAVH="
                + SecureIdentity.hash(node.avatar.getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "\0")
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] result = Arrays.copyOf(hello, hello.length + suffix.length);
        System.arraycopy(suffix, 0, result, hello.length, suffix.length);
        return result;
    }

    Socket securePeerConnect(Peer peer)throws IOException{
        Socket socket=node.connectPeer(peer,peer.endpoint.getPort(),new ConnectCancellation(),true);
        try{
            socket.getOutputStream().write(new byte[]{
                'F','Q','2','\n'
            });
            return socket;
        }
        catch(IOException e){
            LanNode.closeSocket(socket);
            node.releaseConnection(socket);
            throw e;
        }
    }

    void requireSecurePeer(String id,String fingerprint)throws IOException {
        if(id==null||fingerprint==null)throw new IOException("对方版本过旧，不支持加密通信，请升级至 0.8 及以上版本。");
        if(node.security==null)throw new IOException("本机加密身份未就绪，请重新连接。");
    }

    void requireSecurePeer(Peer peer)throws IOException {requireSecurePeer(peer.deviceId,peer.fingerprint);}

    void verifyPeer(Peer peer)throws IOException {
        verifyPeer(peer,null);
    }

    void verifyPeer(Peer peer,Transfer transfer)throws IOException {
        requireSecurePeer(peer);
        int epoch = transfer != null && transfer.expectedEpoch != null ? transfer.expectedEpoch : node.transportEpoch();
        ConnectCancellation cancellation=new ConnectCancellation();Socket raw=null;
        if(transfer!=null)synchronized(transfer){if(transfer.isCancelled())throw new IOException("已取消发送");transfer.connecting=cancellation;}
        try {
        raw=node.connectPeer(peer,peer.endpoint.getPort(),cancellation,true);
        if(transfer!=null)transfer.attach(raw);
        raw.getOutputStream().write(new byte[]{'F','Q','2','\n'});
        try(SSLSocket tls=authenticatedClient(raw,peer.fingerprint)){
            Protocol.Packet remote = authenticateSecureClient(
                    tls, peer.deviceId, peer.fingerprint, peer.name, false, transfer != null && transfer.requireTrust);
            SecureIdentity.writeText(tls.getOutputStream(),"V\n"+node.port);
            SecureIdentity.writeFrame(tls.getOutputStream(),secureHello());
            if(!"OK".equals(SecureIdentity.readText(tls.getInputStream(),16)))throw new IOException("身份验证未完成");
            node.discovery.verifyInEpoch(remote, peer.endpoint, epoch);
        }
        } finally{
            if(transfer!=null)synchronized(transfer){transfer.detach(raw);if(transfer.connecting==cancellation)transfer.connecting=null;}
            cancellation.close();LanNode.closeSocket(raw);if(raw!=null)node.releaseConnection(raw);
        }
    }

    Protocol.Packet authenticateSecureClient(SSLSocket socket,String id,String fingerprint,String name)throws IOException {
        return authenticateSecureClient(socket,id,fingerprint,name,false);
    }

    Protocol.Packet authenticateSecureClient(SSLSocket socket,String id,String fingerprint,String name,boolean sync)throws IOException {
        return authenticateSecureClient(socket,id,fingerprint,name,sync,false);
    }

    Protocol.Packet authenticateSecureClient(SSLSocket socket,String id,String fingerprint,String name,boolean sync,boolean requireTrust)throws IOException {
        return authenticateSecureClient(socket,id,fingerprint,name,sync,requireTrust,false);
    }
    Protocol.Packet authenticateSecureClient(SSLSocket socket,String id,String fingerprint,String name,boolean sync,boolean requireTrust,boolean scanned)throws IOException {
        int version=scanned?node.security.checkScannedIdentity(id,fingerprint):0;
        byte[] outgoing=sync?secureSyncHello():secureHello();
        if(scanned){byte[] flag="FQPAIR=1\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);byte[] marked=java.util.Arrays.copyOf(outgoing,outgoing.length+flag.length);System.arraycopy(flag,0,marked,outgoing.length,flag.length);outgoing=marked;}
        socket.setSoTimeout(45000);SecureIdentity.writeFrame(socket.getOutputStream(),outgoing);
        RequestInput hello=new RequestInput(socket);hello.begin(5000);Protocol.Packet remote=Protocol.parse(SecureIdentity.readFrame(hello,Protocol.HELLO_FRAME_BYTES));
        if(remote==null||!id.equals(remote.deviceId)||!fingerprint.equals(remote.fingerprint))throw new SecureIdentity.TrustException("对方设备身份与所选联系人不一致");
        boolean accepted=scanned||(requireTrust||sync&&!hasPendingFor(id,fingerprint)?node.security.isTrusted(id,fingerprint):node.security.ensureTrusted(id,fingerprint,name));SecureIdentity.writeText(socket.getOutputStream(),accepted?"YES":"NO");
        RequestInput response=new RequestInput(socket);
        response.begin(45000);
        if(!accepted||!"YES".equals(SecureIdentity.readText(response,16)))throw new SecureIdentity.TrustException("设备配对未通过，请在两端核对后重试");
        if(scanned)node.security.trustScanned(id,fingerprint,version);
        return remote;
    }

    Protocol.Packet authenticateSecureServer(SSLSocket socket)throws IOException {
        RequestInput hello=new RequestInput(socket);hello.begin(5000);Protocol.Packet remote=Protocol.parse(SecureIdentity.readFrame(hello,Protocol.HELLO_FRAME_BYTES));
        if(remote==null||remote.deviceId==null||!SecureIdentity.remoteFingerprint(socket).equals(remote.fingerprint))throw new IOException("加密连接身份无效");
        SecureIdentity.writeFrame(socket.getOutputStream(),secureHello());
        boolean accepted=remote.mode()==Protocol.ABSENCE
            ?(node.security.isTrusted(remote.deviceId,remote.fingerprint)||(hasPendingFor(remote.deviceId,remote.fingerprint)&&node.security.ensureTrusted(remote.deviceId,remote.fingerprint,remote.body)))
            :node.security.ensureTrusted(remote.deviceId,remote.fingerprint,remote.body+" ("+socket.getInetAddress().getHostAddress()+")",remote.scannedPairing);
        RequestInput response=new RequestInput(socket);
        response.begin(45000);
        boolean other="YES".equals(SecureIdentity.readText(response,16));
        SecureIdentity.writeText(socket.getOutputStream(),accepted&&other?"YES":"NO");
        return accepted&&other?remote:null;
    }
}
