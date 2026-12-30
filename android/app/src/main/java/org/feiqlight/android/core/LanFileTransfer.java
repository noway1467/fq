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
import org.feiqlight.android.core.LanNode.*;

/** 直连与反向文件流、连接复用和断点提交。 */
final class LanFileTransfer {
    private static final int RETRY_READ_TIMEOUT_MS = 12000;
    private final LanNode node;

    LanFileTransfer(LanNode node) { this.node=node; }
    private final Object downloadGate = new Object();
    volatile int downloadLimitKiB;
    private long downloadDeadline;
    private int downloadRate, downloadEpoch;

    // 同一节点的下载共用时间预算。退出锁后再等待，切网和取消最多等待一个检查周期。
    private void paceDownload(int bytes, int epoch, Transfer task) throws IOException {
        int rate = downloadLimitKiB;
        if (rate == 0) return;
        long deadline;
        synchronized (downloadGate) {
            long now = System.nanoTime();
            if (downloadRate != rate || downloadEpoch != epoch) {
                downloadDeadline = now;
                downloadRate = rate;
                downloadEpoch = epoch;
            }
            long cost = (long) Math.ceil(bytes * 1_000_000_000.0 / (rate * 1024L));
            deadline = Math.max(now - 20_000_000L, downloadDeadline) + cost;
            downloadDeadline = deadline;
            if (deadline - now < 10_000_000L) return;
        }
        while (downloadLimitKiB == rate) {
            if (task.isCancelled()) throw new IOException("已取消传输");
            if (epoch != node.transportEpoch()) throw new IOException("网络已变化，请重新接收");
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return;
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(50_000_000L, remaining));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("已中断接收");
            }
        }
    }

    FileConnection createFileConnection(Socket raw,SSLSocket tls,Peer peer) {
        FileConnection channel=new FileConnection();channel.raw=raw;channel.tls=tls;channel.deviceId=peer.deviceId;channel.fingerprint=peer.fingerprint;
        channel.endpoint=new InetSocketAddress(raw.getInetAddress(),raw.getPort());channel.epoch=node.transportEpoch();
        synchronized(node.gate){node.fileBatchPeers.put(raw,peer.deviceId);}return channel;
    }

    void closeFileConnection(FileConnection channel) {
        if(channel==null)return;
        synchronized(node.gate) {
            node.idleFileConnections.remove(channel);
            if(channel.idleTimeout!=null)channel.idleTimeout.cancel(false);
            LanNode.closeSocket(channel.raw);LanNode.closeSocket(channel.tls);
            node.releaseConnection(channel.raw);node.fileBatchPeers.remove(channel.raw);
        }
    }

    void closeFileBatches(String deviceId) {
        synchronized(node.gate) {
            List<Socket> sockets=new ArrayList<>();
            for(Map.Entry<Socket,String> entry:node.fileBatchPeers.entrySet())if(deviceId==null||deviceId.equals(entry.getValue()))sockets.add(entry.getKey());
            for(Socket socket:sockets)LanNode.closeSocket(socket);
            for(FileConnection channel:new ArrayList<>(node.idleFileConnections))if(deviceId==null||deviceId.equals(channel.deviceId))closeFileConnection(channel);
        }
    }

    void discardFileBatch(Peer peer) {
        synchronized(node.gate){for(FileConnection channel:new ArrayList<>(node.idleFileConnections))if(peer.deviceId.equals(channel.deviceId))closeFileConnection(channel);}
    }
    void discardFileBatch(Transfer task) {
        if(task==null)return;
        synchronized(node.gate){FileConnection channel=task.parkedBatch;if(channel!=null&&channel.parkedBy==task&&node.idleFileConnections.contains(channel))closeFileConnection(channel);task.parkedBatch=null;}
    }

    FileConnection takeFileConnection(Peer peer) {
        synchronized(node.gate) {
            for(FileConnection channel:new ArrayList<>(node.idleFileConnections)) {
                if(node.closed||channel.epoch!=node.transportEpoch||channel.raw.isClosed()||channel.tls.isClosed()||!node.security.isTrusted(channel.deviceId,channel.fingerprint)||
                    System.nanoTime()-channel.idleSince>=TimeUnit.MILLISECONDS.toNanos(LanNode.BATCH_FILE_IDLE_MILLISECONDS)){closeFileConnection(channel);continue;}
                if(!channel.deviceId.equals(peer.deviceId)||!channel.fingerprint.equals(peer.fingerprint)||!channel.endpoint.equals(peer.endpoint))continue;
                node.idleFileConnections.remove(channel);channel.parkedBy=null;channel.idleTimeout.cancel(false);return channel;
            }
            return null;
        }
    }

    void returnFileConnection(FileConnection channel,Transfer transfer) {
        synchronized(node.gate) {
            if(node.closed||transfer.isCancelled()||channel.files>=LanNode.BATCH_FILE_LIMIT||channel.epoch!=node.transportEpoch||channel.raw.isClosed()||channel.tls.isClosed()||
                !node.security.isTrusted(channel.deviceId,channel.fingerprint)) {closeFileConnection(channel);return;}
            while(node.idleFileConnections.size()>=node.concurrentReceiveLimit)closeFileConnection(node.idleFileConnections.get(0));
            node.idleFileConnections.add(channel);
            channel.parkedBy=transfer;transfer.parkedBatch=channel;
            channel.idleSince=System.nanoTime();
            channel.idleTimeout=node.timer.schedule(()->{synchronized(node.gate){if(node.idleFileConnections.contains(channel)&&System.nanoTime()-channel.idleSince>=
                TimeUnit.MILLISECONDS.toNanos(LanNode.BATCH_FILE_IDLE_MILLISECONDS))closeFileConnection(channel);}},LanNode.BATCH_FILE_IDLE_MILLISECONDS,TimeUnit.MILLISECONDS);
        }
    }

    boolean tryBeginOfferStream(String key,java.util.function.Predicate<Offer> authorize,Socket client,long[] version,Offer[] selected) {
        synchronized(StoredOffers.writer){synchronized(node.gate){
            Offer offer=node.offers.get(key);
            if(!node.closed&&offer!=null&&!offer.canceled&&!offer.sourceMissing&&offer.expires>=System.nanoTime()&&authorize.test(offer)){
                offer.expires=System.nanoTime()+TimeUnit.DAYS.toNanos(7);
                version[0]=++offer.progressVersion;
                offer.pausePendingForVersion = 0;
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

    void endOfferStream(Offer offer,Socket client){if(offer!=null&&client!=null)synchronized(node.gate){offer.activeSockets.remove(client);offer.activeStreams.remove(client);}}

    void pauseOfferStream(Protocol.Packet sender, Protocol.Cancellation pause) {
        Offer offer;
        long version;
        int percent;
        synchronized (node.gate) {
            offer = node.offers.get(pause.packet + ":" + pause.fileId);
            if (offer == null || offer.canceled || LanOfferStore.isOfferCompleted(offer)
                    || !Objects.equals(offer.deviceId, sender.deviceId)
                    || !Objects.equals(offer.fingerprint, sender.fingerprint)) return;
            if (!offer.activeStreams.isEmpty()) {
                offer.pausePendingForVersion = offer.progressVersion;
                return;
            }
            version = ++offer.progressVersion;
            offer.state = "对方已暂停";
            percent = offer.percent;
        }
        node.offerStore.progress(offer, version, percent, "对方已暂停");
    }

    void interruptedOfferStream(Offer offer,Socket client,long version) {
        int percent;
        boolean paused;
        synchronized(node.gate) {
            endOfferStream(offer,client);
            if(offer.canceled)return;
            paused = offer.pausePendingForVersion == version;
            if (paused) offer.pausePendingForVersion = 0;
            if(!offer.activeStreams.isEmpty()) {
                if(offer.progressVersion==version)offer.progressVersion=Collections.max(offer.activeStreams.values());
                return;
            }
            percent=offer.percent;
        }
        node.offerStore.progress(offer, version, percent, paused ? "对方已暂停" : "传输中断或保存确认未送达");
    }

    static int storedTimeoutMilliseconds(long size) {
        return (int)(45000+Math.min(555,Math.max(0,size)/(8L*1024*1024))*1000);
    }

    void pushSecureFile(Peer peer, long number, long id, long offset, int epoch) {
        Offer offer;
        synchronized (node.gate) {
            offer = node.offers.get(number + ":" + id);
            if (epoch != node.transportEpoch || offer == null || offer.canceled || !offer.activeSockets.isEmpty()) return;
        }
        if (offer.deviceId == null || !offer.deviceId.equals(peer.deviceId)
                || !Objects.equals(offer.fingerprint, peer.fingerprint) || offset < 0 || offset > offer.size
                || offer.expires < System.nanoTime()) return;
        if(!offer.pushing.compareAndSet(false,true))return;
        Socket raw=null;
        try {
            raw=node.secureConnect(peer.endpoint,s->node.connectionFingerprints.put(s,peer.fingerprint),ConnectionClass.DATA);
            try(SSLSocket socket=node.sessions.authenticatedClient(raw,peer.fingerprint)) {
                socket.setSoTimeout(45000);
                Protocol.Packet remote=node.sessions.authenticateSecureClient(socket,peer.deviceId,peer.fingerprint,peer.name);
                node.discovery.verifyInEpoch(remote, peer.endpoint, epoch);
                synchronized(node.gate){if(offer.canceled||!offer.activeSockets.isEmpty())return;}
                SecureIdentity.writeText(socket.getOutputStream(),"P\n"+node.port);
                SecureIdentity.writeFrame(socket.getOutputStream(),Protocol.encode(node.sequence.incrementAndGet(),node.login,node.host,Protocol.GET_FILE|Protocol.UTF8,
                    Long.toHexString(number)+":"+Long.toHexString(id)+":"+Long.toHexString(offset)+":",null,node.deviceId,null,node.security.fingerprint));
                streamOffer(socket,number+":"+id,candidate->candidate==offer&&Objects.equals(candidate.deviceId,peer.deviceId)
                    &&Objects.equals(candidate.fingerprint,peer.fingerprint)&&offset>=0&&offset<=candidate.size&&candidate.activeSockets.isEmpty(),offset);
            }
        } catch(IOException|RuntimeException ignored) { }
        finally {
            offer.pushing.set(false);
            if(raw!=null){LanNode.closeSocket(raw);node.releaseConnection(raw);}
        }
    }

    void streamOffer(SSLSocket socket,String key,java.util.function.Predicate<Offer> authorize,long offset)throws IOException {
        long[] versionOut=new long[1];Offer[] selected=new Offer[1];
        if(!tryBeginOfferStream(key,authorize,socket,versionOut,selected)) {
            boolean revoked;
            synchronized(node.gate){Offer current=node.offers.get(key);revoked=!node.closed&&(current==null||(current.canceled||current.expires<System.nanoTime())&&authorize.test(current));}
            if(revoked)SecureIdentity.writeText(socket.getOutputStream(),"REVOKED");
            throw new IOException("文件授权无效或已取消");
        }
        Offer offer=selected[0];long version=versionOut[0];
        AtomicLong lastWrite=new AtomicLong(System.nanoTime());
        ScheduledFuture<?> deadline=node.timer.scheduleWithFixedDelay(()->{
            if(System.nanoTime()-lastWrite.get()>TimeUnit.SECONDS.toNanos(60))try{
                socket.close();
            }
            catch(IOException ignored){
            }
        },5,5,TimeUnit.SECONDS);
        try {
            if(!node.offerStore.sourceUnchanged(offer))throw new IOException("源文件已改变");
            SecureIdentity.writeText(socket.getOutputStream(),"OK\n"+offer.size+"\n"+offer.sha256);
            TransferRate rate=new TransferRate(offset);long startedAt=System.nanoTime(),renewed=startedAt;long sent=offset;
            try(InputStream file=openOffer(offer,offset)) {
                node.offerStore.progress(offer,version,(int)(offset*100.0/Math.max(1,offer.size)),"发送中",0);
                byte[] buffer=new byte[65536];
                while(sent<offer.size){
                    int count=file.read(buffer,0,(int)Math.min(buffer.length,offer.size-sent));
                    if(count<0)throw new EOFException("源文件读取中断");
                    socket.getOutputStream().write(buffer,0,count);
                    sent+=count;
                    lastWrite.set(System.nanoTime());
                    if(lastWrite.get()-renewed>=TimeUnit.SECONDS.toNanos(5)) {
                        renewed=lastWrite.get();synchronized(node.gate){offer.expires=renewed+TimeUnit.DAYS.toNanos(7);}
                    }
                    if(rate.update(sent,(System.nanoTime()-startedAt)/1000000.0)) {
                        synchronized (node.gate) {
                            if (offer.pausePendingForVersion == version) offer.pausePendingForVersion = 0;
                        }
                        node.offerStore.progress(offer,version,(int)(sent*100.0/Math.max(1,offer.size)),"发送中",rate.bytesPerSecond());
                    }
                }
            }
            socket.getOutputStream().flush();
            synchronized(node.gate){offer.expires=System.nanoTime()+TimeUnit.DAYS.toNanos(7);}
            deadline.cancel(false);
            socket.setSoTimeout(storedTimeoutMilliseconds(offer.size));
            node.offerStore.progress(offer,version,100,TransferStage.AWAITING_SAVE);
            if(SecureIdentity.readText(socket.getInputStream(),128).equals("STORED\n"+offer.sha256)){
                try{
                    node.offerStore.storeOfferCompletion(offer);
                }
                catch(IOException error){
                    node.listener.error("文件完成状态保存失败："+error.getMessage());
                    throw error;
                }
            } else throw new IOException("文件保存确认边界无效");
        } catch(IOException e){interruptedOfferStream(offer,socket,version);throw e;}
        finally {deadline.cancel(false);endOfferStream(offer,socket);}
    }

    void receiveSecureFile(Peer peer,long packet,Protocol.Attachment file,File destination,Transfer transfer,Progress progress)throws IOException {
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
                long offset=output.size();if(offset>file.size){output.truncate(0);offset=0;}output.position(offset);
                synchronized(node.gate) {
                    long available=node.receiveAvailableSpace.applyAsLong(destination.getAbsoluteFile().getParentFile());
                    for(long reserved:node.receiveReservations.values())available-=reserved;
                    if(file.size-offset>available)throw new IOException("接收空间不足，已计入其他正在接收的文件");
                    node.receiveReservations.put(part,file.size-offset);
                }
                channel=takeFileConnection(peer);
                borrowedConnection=channel!=null;
                int receiveEpoch=node.transportEpoch();
                String[] response;
                while(true) {
                    if(transfer.isCancelled())throw new IOException("已取消传输");
                    if(receiveEpoch!=node.transportEpoch())throw new IOException("网络已变化，请重新接收");
                    pd=new PendingDownload(peer.deviceId,peer.fingerprint,packet,file.id,offset);
                    pd.requireTrust=transfer.requireTrust;
                    PendingDownload activePd=pd;
                    if(channel!=null) {
                        raw=channel.raw;directTls=channel.tls;pd.directSocket=raw;pd.claimed.set(true);transfer.attach(raw);
                    } else {
                        synchronized(node.gate){node.pendingDownloads.add(pd);}
                        nudge=node.timer.schedule(()->{
                            if(!activePd.claimed.get()&&!node.closed) {
                                try{node.send(node.encode(Protocol.ENTRY|Protocol.CAP_UTF8|Protocol.FILE,Protocol.field(node.nickname),Protocol.field(node.group)),peer.endpoint);}catch(IOException ignored){}
                            }
                        },150,TimeUnit.MILLISECONDS);
                    }
                    long waitUntil=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
                    IOException connectError=null;
                    if(channel==null)try {
                        raw=node.secureConnect(peer.endpoint,s->{
                            activePd.directSocket=s;
                            node.connectionFingerprints.put(s,peer.fingerprint);
                            try{transfer.attach(s);}catch(IOException e){throw new UncheckedIOException(e);}
                        },ConnectionClass.DATA);
                        directTls=node.sessions.authenticatedClient(raw,peer.fingerprint);
                        directTls.setSoTimeout(45000);
                        Protocol.Packet remote=node.sessions.authenticateSecureClient(directTls,peer.deviceId,peer.fingerprint,peer.name,false,transfer.requireTrust);
                        node.discovery.verifyInEpoch(remote, peer.endpoint, receiveEpoch);
                        if(pd.claimed.compareAndSet(false,true)) {
                            synchronized(node.gate){node.pendingDownloads.remove(pd);}
                            if(remote.batchFiles)channel=createFileConnection(raw,directTls,peer);
                        } else {
                            try{directTls.close();}catch(IOException ignored){}directTls=null;
                        }
                    } catch(UncheckedIOException e) {
                        connectError=e.getCause();
                        if(directTls!=null){LanNode.closeSocket(directTls);directTls=null;}
                    } catch(IOException e) {
                        connectError=e;
                        if(directTls!=null){LanNode.closeSocket(directTls);directTls=null;}
                    }
                    if(directTls==null) {
                        pd.directFailed=true;
                        if(raw!=null){LanNode.closeSocket(raw);node.releaseConnection(raw);raw=null;}
                        if(transfer.isCancelled())throw new IOException("已取消传输");
                        String msg=connectError==null?null:connectError.getMessage();
                        if(connectError instanceof SecureIdentity.TrustException||connectError instanceof javax.net.ssl.SSLException||connectError instanceof ConnectionCapacityException
                            ||"测试模式不能访问局域网".equals(msg)||"策略拒绝连接".equals(msg))throw connectError;
                        while(pd.pushedSocket==null&&node.heartbeatRetry>=TimeUnit.SECONDS.toNanos(1)&&System.nanoTime()<waitUntil) {
                            if(transfer.isCancelled()||node.closed)throw new IOException("已取消传输");
                            try{if(pd.ready.await(100,TimeUnit.MILLISECONDS))break;}
                            catch(InterruptedException ie){Thread.currentThread().interrupt();throw new IOException("已取消传输");}
                        }
                        if(pd.pushedSocket==null)throw connectError!=null?connectError:new IOException("加密连接超时。");
                        transfer.attach(pd.pushedClient);
                    }
                    if(directTls==null)response=SecureIdentity.readText(pd.pushedSocket.getInputStream(),256).split("\\n",-1);
                    else {
                        byte[] request=Protocol.encode(node.sequence.incrementAndGet(),node.login,node.host,Protocol.GET_FILE|Protocol.UTF8,
                            Long.toHexString(packet)+":"+Integer.toHexString(file.id)+":"+Long.toHexString(offset)+":",null,node.deviceId,null,node.security.fingerprint);
                        if(transfer.isCancelled())throw new IOException("已取消传输");
                        try {
                            SecureIdentity.writeText(directTls.getOutputStream(),"F\n"+node.port);SecureIdentity.writeFrame(directTls.getOutputStream(),request);
                            response=SecureIdentity.readText(directTls.getInputStream(),256).split("\\n",-1);break;
                        } catch(IOException error) {
                            if(!borrowedConnection||transfer.isCancelled()||channel.epoch!=node.transportEpoch()||!node.security.isTrusted(peer.deviceId,peer.fingerprint)||
                                !(error instanceof EOFException||error instanceof SocketException))throw error;
                            // 重试重新登记反向 P，沿用新任务的信任、代次和取消检查。
                            borrowedConnection=false;closeFileConnection(channel);channel=null;
                            directTls=null;raw=null;
                            if(nudge!=null){nudge.cancel(false);nudge=null;}
                            synchronized(node.gate){node.pendingDownloads.remove(pd);}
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
                java.security.MessageDigest sha;try{sha=java.security.MessageDigest.getInstance("SHA-256");}catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
                int previousTimeout = socket.getSoTimeout();
                if (transfer.retryOnStall && received < file.size) socket.setSoTimeout(RETRY_READ_TIMEOUT_MS);
                while(received<file.size){
                    if(transfer.isCancelled())throw new IOException("已取消传输");
                    int count;
                    try {
                        int limit = downloadLimitKiB;
                        int chunk = limit == 0 ? buffer.length : Math.min(buffer.length, limit * 64);
                        count = socket.getInputStream().read(buffer, 0, (int) Math.min(chunk, file.size - received));
                    } catch (SocketTimeoutException timeout) {
                        throw new IOException("等待文件数据超时", timeout);
                    }
                    if(count<0)throw new IOException("传输中断，已保留断点");
                    paceDownload(count, receiveEpoch, transfer);
                    java.nio.ByteBuffer bytes=java.nio.ByteBuffer.wrap(buffer,0,count);
                    while(bytes.hasRemaining())output.write(bytes);
                    if(offset==0)sha.update(buffer,0,count);
                    received+=count;
                    synchronized(node.gate){node.receiveReservations.put(part,file.size-received);}
                    if(rate.update(received,(System.nanoTime()-startedAt)/1000000.0)
                        &&progress!=null)progress.update((int)(received*100.0/Math.max(1,file.size)),rate.bytesPerSecond());
                }
                if (transfer.retryOnStall && offset < file.size) socket.setSoTimeout(previousTimeout);
                output.force(true);if(progress!=null)progress.stage("正在校验");
                if(offset>0) {
                    output.position(0);java.nio.ByteBuffer bufferView=java.nio.ByteBuffer.wrap(buffer);int count;long checked=0,lastCheck=System.nanoTime();
                    while((count=output.read(bufferView))>0) {
                        if(transfer.isCancelled())throw new IOException("已取消传输");sha.update(buffer,0,count);checked+=count;bufferView.clear();
                        if(node.verificationRead!=null)node.verificationRead.accept(count);
                        if(progress!=null&&(System.nanoTime()-lastCheck>=TimeUnit.MILLISECONDS.toNanos(250)||checked==file.size)){progress.stage("正在校验 "+(int)(checked*100.0/Math.max(1,file.size))+"%");lastCheck=System.nanoTime();}
                    }
                }
                StringBuilder hash=new StringBuilder();for(byte value:sha.digest())hash.append(String.format(Locale.ROOT,"%02x",value&255));
                if(!hash.toString().equals(file.sha256)){output.truncate(0);throw new IOException("文件校验失败，已清除错误断点");}
            }
            if(transfer.isCancelled())throw new IOException("已取消传输");Files.move(part.toPath(),destination.toPath());
            node.cancelPendingPause(peer, packet, file.id);
            SSLSocket socket=directTls!=null?directTls:pd.pushedSocket;
            // 本地提交成功后仍要继续 SAF 导出；远端边界丢失只丢弃复用连接。
            try {
                SecureIdentity.writeText(socket.getOutputStream(),"STORED\n"+file.sha256);
                if(channel!=null) {
                    String boundary=SecureIdentity.readText(socket.getInputStream(),16);
                    if(!"NEXT".equals(boundary)&&!"DONE".equals(boundary))throw new IOException("批量文件边界确认无效，连接已丢弃");
                    channel.files++;reuseConnection="NEXT".equals(boundary);
                } else node.releaseQueue.queueRelease(peer,"stored:"+packet+":"+file.id+":"+file.sha256);
            }catch(IOException e){node.releaseQueue.queueRelease(peer,"stored:"+packet+":"+file.id+":"+file.sha256);node.listener.error("文件已校验保存，远端确认待自动同步；连接已丢弃");}
            if(progress!=null)progress.update(100);
        } finally {
            synchronized(node.gate){node.receiveReservations.remove(part);}
            if(nudge!=null)nudge.cancel(false);
            if(pd!=null){synchronized(node.gate){node.pendingDownloads.remove(pd);}pd.done.countDown();
                if(pd.pushedSocket!=null)LanNode.closeSocket(pd.pushedSocket);
                if(pd.pushedClient!=null){LanNode.closeSocket(pd.pushedClient);node.releaseConnection(pd.pushedClient);}
            }
            if(channel!=null&&reuseConnection)transfer.detach(raw);
            if(channel!=null) {
                if(reuseConnection)returnFileConnection(channel,transfer);else closeFileConnection(channel);
                directTls=null;raw=null;
            }
            if(directTls!=null)try{directTls.close();}catch(IOException ignored){}
            if(raw!=null){LanNode.closeSocket(raw);node.releaseConnection(raw);}
            if(owned&&(revoked||transfer.isCancelled()&&!transfer.isPaused()||part.length()==0))Files.deleteIfExists(part.toPath());
        }
    }

    InputStream openOffer(Offer offer,long offset)throws IOException {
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

    static void cleanExpiredPartial(File part,long cutoff)throws IOException {
        synchronized(LanNode.receivingPaths){if(!LanNode.activePartials.contains(part.getAbsoluteFile())&&part.lastModified()<cutoff)Files.deleteIfExists(part.toPath());}
    }

    static void discardPartial(Peer peer,long packet,Protocol.Attachment file,File destination)throws IOException {
        String key=destination.getCanonicalPath();
        synchronized(LanNode.receivingPaths){
            if(LanNode.receivingPaths.contains(key))throw new IOException("接收任务尚未释放断点");
            Files.deleteIfExists(partialFile(peer,packet,file,destination).toPath());
            if(peer.host!=null&&!peer.host.isEmpty()){File legacy=legacyPartial(peer,packet,file,destination);if(Files.isRegularFile(legacy.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))Files.deleteIfExists(legacy.toPath());}
        }
    }

    void receiveFile(Peer peer,long packet,Protocol.Attachment file,File destination,Transfer transfer,Progress progress) throws IOException {
        node.sessions.requireSecurePeer(peer.deviceId,peer.fingerprint);
        if (!transfer.isCancelled()) node.cancelPendingPause(peer, packet, file.id);
        String key=destination.getCanonicalPath();
        File part=partialFile(peer,packet,file,destination).getAbsoluteFile(),legacy=legacyPartial(peer,packet,file,destination).getAbsoluteFile();
        synchronized(LanNode.receivingPaths) { if(!LanNode.receivingPaths.add(key)) throw new IOException("同一目标正在接收，请等待当前任务完成");LanNode.activePartials.add(part);LanNode.activePartials.add(legacy); }
        // 文件锁在关闭后才能移动；目标锁必须覆盖最终提交，避免两个任务在这个间隙串用断点。
        try {
            receiveSecureFile(peer,packet,file,destination,transfer,progress);
        }
        finally { synchronized(LanNode.receivingPaths) { LanNode.receivingPaths.remove(key);LanNode.activePartials.remove(part);LanNode.activePartials.remove(legacy); } }
    }

    static File partialFile(Peer peer,long packet,Protocol.Attachment file,File destination) {
        String identity=(peer.deviceId!=null?peer.deviceId:peer.id())+"\n"+peer.fingerprint+"\n"+packet+"\n"+file.id+"\n"+file.size+"\n"+file.sha256+"\n"+destination.getAbsolutePath();
        return new File(destination.getAbsoluteFile().getParentFile(),".feiq-"+SecureIdentity.hash(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8))+".part");
    }

    static File legacyPartial(Peer peer,long packet,Protocol.Attachment file,File destination) {
        String identity=peer.id()+"\n"+peer.host+"\n"+packet+"\n"+file.id+"\n"+file.name+"\n"+file.size+"\n"+file.modified;
        return new File(destination.getPath()+"."+SecureIdentity.hash(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8))+".part");
    }

    static File resolvePartial(Peer peer,long packet,Protocol.Attachment file,File destination)throws IOException {
        File part=partialFile(peer,packet,file,destination);
        if(!part.exists()&&peer.host!=null&&!peer.host.isEmpty()) {
            File legacy=legacyPartial(peer,packet,file,destination);
            if(Files.isRegularFile(legacy.toPath(),java.nio.file.LinkOption.NOFOLLOW_LINKS))Files.move(legacy.toPath(),part.toPath());
        }
        return part;
    }

    static long partialLength(Peer peer,long packet,Protocol.Attachment file,File destination)throws IOException {
        synchronized(LanNode.receivingPaths) {
            if(LanNode.receivingPaths.contains(destination.getCanonicalPath()))return partialFile(peer,packet,file,destination).length();
            return resolvePartial(peer,packet,file,destination).length();
        }
    }

    static long availableSpace(File directory) { return Math.max(0,directory.getUsableSpace()-16L*1024*1024); }

    static void requireSpace(File directory,long extra) throws IOException {
        if(extra<0 || extra>availableSpace(directory)) throw new IOException("存储空间不足（保留 16 MiB 安全余量），请清理文件或更换存储位置");
    }
}
