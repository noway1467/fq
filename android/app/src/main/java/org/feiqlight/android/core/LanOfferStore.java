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

/** 出站邀请的授权、持久化和保存回执。 */
final class LanOfferStore {
    private final LanNode node;
    private final Map<String,Offer> canceledOffers=new HashMap<>();

    LanOfferStore(LanNode node) { this.node=node; }

    static boolean isOfferCompleted(Offer offer){return offer!=null&&(offer.stored||StoredOffers.isCompletedState(offer.state));}

    static boolean isUnconfirmedState(String state){String value=state==null?"":state;return "等待确认".equals(value)||value.contains("未确认")||value.contains("失败");}

    boolean hasActiveOutgoingTransfer(String peerId,long packet){
        synchronized(node.gate){
            return node.offers.values().stream().anyMatch(o->o.peer.id().equals(peerId)&&o.packet==packet&&!o.canceled&&!o.activeSockets.isEmpty());
        }
    }

    boolean hasActiveOutgoingTransfer(String peerId){synchronized(node.gate){return node.offers.values().stream().anyMatch(o->o.peer.id().equals(peerId)&&!o.canceled&&!o.activeSockets.isEmpty());}}

    boolean canCancelOutgoing(String peerId,long packet){
        synchronized(node.gate){
            Pending item=node.pending.get(packet);
            return (item!=null&&!item.canceled&&!item.delivered&&item.peer.id().equals(peerId))||node.offers.values().stream().anyMatch(o->o.peer.id().equals(peerId)
                &&o.packet==packet&&!o.canceled&&o.expires>=System.nanoTime()&&!isOfferCompleted(o));
        }
    }

    boolean hasUndeliveredOutgoing(String peerId,long packet,String state){
        synchronized(node.gate){
            Pending item=node.pending.get(packet);
            return item!=null&&!item.canceled&&!item.delivered&&item.peer.id().equals(peerId)||isUnconfirmedState(state)
                &&node.offers.values().stream().anyMatch(o->o.peer.id().equals(peerId)&&o.packet==packet&&!o.canceled&&!isOfferCompleted(o));
        }
    }

    boolean cancelOutgoing(String peerId,long packet)throws IOException{return cancelOutgoing(peerId,packet,null,true);}

    boolean cancelOutgoing(String peerId,long packet,String knownState,boolean notify)throws IOException{return cancelOutgoingInternal(peerId,packet,knownState,notify,false);}

    boolean canCancelOutgoingFile(String peerId,long packet,int fileId) {
        synchronized(node.gate) {
            Offer offer=node.offers.get(packet+":"+fileId);
            return offer!=null&&offer.peer.id().equals(peerId)&&!offer.canceled&&!isOfferCompleted(offer);
        }
    }
    boolean cancelOutgoingFile(String peerId,long packet,int fileId,String knownState,boolean notify)throws IOException {
        Offer selected;Pending delivery;Peer target;Socket connecting=null;List<Socket> sockets;boolean ended;
        synchronized(StoredOffers.writer) {
            Map<String,Offer> remaining;String key=packet+":"+fileId;
            synchronized(node.gate) {
                selected=node.offers.get(key);
                if(selected==null||!selected.peer.id().equals(peerId)||selected.canceled||isOfferCompleted(selected))return false;
                remaining=new HashMap<>(node.offers);remaining.remove(key);
                Pending candidate=node.pending.get(packet);
                delivery=candidate!=null&&!candidate.canceled&&!candidate.delivered&&candidate.peer.id().equals(peerId)?candidate:null;
                ended=delivery!=null&&delivery.message.text.isEmpty()&&remaining.values().stream().noneMatch(o->o.peer.id().equals(peerId)&&o.packet==packet&&!o.canceled);
                Peer peer=delivery==null?selected.peer:delivery.peer;
                target=new Peer(peer.endpoint,peer.login,peer.host,peer.name,peer.group);target.conversationId=peer.id();
                target.deviceId=selected.deviceId;target.fingerprint=selected.fingerprint;
                if(!Objects.equals(peer.deviceId,target.deviceId)||!Objects.equals(peer.fingerprint,target.fingerprint))target.endpoint=null;
            }
            Map<String,Offer> cancellations=new HashMap<>(canceledOffers);cancellations.put(key,selected);
            saveOffers(remaining,cancellations);
            synchronized(node.gate) {
                node.offers.remove(key);selected.canceled=true;selected.state="已取消发送";selected.progressVersion++;
                if(selected.message!=null)selected.message.canceledFileIds.add(fileId);
                if(delivery!=null)delivery.message.canceledFileIds.add(fileId);
                sockets=new ArrayList<>(selected.activeSockets);selected.activeSockets.clear();selected.activeStreams.clear();
                if(ended){delivery.canceled=true;node.pending.remove(packet);connecting=delivery.connectingSocket;delivery.connectingSocket=null;delivery.message.state="已取消发送";}
            }
        }
        if(connecting!=null)LanNode.closeSocket(connecting);
        for(Socket socket:sockets)LanNode.closeSocket(socket);
        if(notify) {
            node.listener.fileProgress(selected.peer,packet,fileId,selected.percent,"已取消发送",0);
            if(ended)node.listener.message(delivery.peer,delivery.message.copy(),true);
            node.releaseQueue.queueRelease(target,"cancel:"+packet+":"+fileId);
        }
        return true;
    }

    boolean cancelUndeliveredOutgoing(String peerId,long packet,String state,boolean notify)throws IOException{return cancelOutgoingInternal(peerId,packet,state,notify,true);}

    boolean cancelOutgoingInternal(String peerId,long packet,String knownState,boolean notify,boolean onlyUndelivered)throws IOException {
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
        synchronized(node.gate){Pending candidate=node.pending.get(packet);if(candidate!=null&&candidate.peer.id().equals(peerId)&&!candidate.canceled&&!candidate.delivered)item=candidate;
            for(Map.Entry<String,Offer> entry:node.offers.entrySet()){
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
            next=new HashMap<>(node.offers);
            for(Map.Entry<String,Offer> entry:selected)next.remove(entry.getKey());
        }
        if (!selected.isEmpty()) {
            // 整批撤销与单项撤销共用持久终态，旧重发不能重新建立已取消的邀请。
            Map<String, Offer> cancellations;
            synchronized (node.gate) { cancellations = new HashMap<>(canceledOffers); }
            for (Map.Entry<String, Offer> entry : selected) cancellations.put(entry.getKey(), entry.getValue());
            saveOffers(next, cancellations);
        }
        synchronized(node.gate){
            if(item!=null){item.canceled=true;node.pending.remove(packet);connecting=item.connectingSocket;item.connectingSocket=null;stateMessage=item.message;wasPending=true;}
            for(Map.Entry<String,Offer> entry:selected){
                Offer offer=entry.getValue();
                offer.canceled=true;
                node.offers.remove(entry.getKey());
                sockets.addAll(offer.activeSockets);
                offer.activeSockets.clear();
                offer.progressVersion++;
                offer.state="已取消发送";
                int percent=offer.percent;if(notify)notices.add(()->node.listener.fileProgress(offer.peer,offer.packet,offer.id,percent,"已取消发送",0));
                if(stateMessage==null&&offer.message!=null)stateMessage=offer.message;
                if(notifyPeer==null)notifyPeer=offer.peer;
            }
            updateState=wasPending||isUnconfirmedState(state)&&!"已送达".equals(state);if(updateState&&stateMessage!=null)stateMessage.state="已取消发送";
        }}
        if(connecting!=null)LanNode.closeSocket(connecting);
        for(Socket socket:sockets)LanNode.closeSocket(socket);
        if(!node.closed)for(Runnable notice:notices)notice.run();
        if(notify&&updateState&&stateMessage!=null)node.listener.message(item!=null?item.peer:notifyPeer,stateMessage.copy(),true);
        if(cancelPeer!=null) {
            node.releaseQueue.queueRelease(cancelPeer,"cancel:"+packet);
        }
        return true;
    }

    void cancelUndeliveredOutgoingForPeer(String peerId)throws IOException { cancelUndeliveredOutgoingForPeer(peerId,Collections.emptyList()); }

    void cancelUndeliveredOutgoingForPeer(String peerId,Collection<Long> unconfirmedPackets)throws IOException {
        List<Map.Entry<Long,String>> messages;
        synchronized(node.gate){
            Map<Long,String> unique=new LinkedHashMap<>();
            for(Pending item:node.pending.values())if(item.peer.id().equals(peerId)&&!item.canceled&&!item.delivered)unique.put(item.message.number,item.message.state);
            for(Offer offer:node.offers.values()){
                String state=offer.message==null?offer.storedMessageState:offer.message.state;
                if(offer.peer.id().equals(peerId)&&!offer.canceled&&isUnconfirmedState(state))unique.putIfAbsent(offer.packet,state);
            }
            if(unconfirmedPackets!=null)for(Long packet:unconfirmedPackets)if(packet!=null)unique.putIfAbsent(packet,"未确认送达");
            messages=new ArrayList<>(unique.entrySet());
        }
        for(Map.Entry<Long,String> entry:messages)cancelUndeliveredOutgoing(peerId,entry.getKey(),entry.getValue(),false);
    }

    String hashSource(Source source)throws IOException {
        return hashSource(source,null);
    }
    String hashSource(Source source,Transfer task)throws IOException {
        try(InputStream input=source.open(0)){return hashInput(input,source.size(),task);}
    }
    private String hashInput(InputStream input,long total,Transfer task)throws IOException {
        if(task!=null)task.attachInput(input);
        try {
            java.security.MessageDigest hash=java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer=new byte[262144];long read=0,started=System.nanoTime(),last=started;TransferRate rate=new TransferRate(0);
            if(task!=null&&task.preparation!=null)task.preparation.update(0,0);
            while(true) {
                if(task!=null&&task.isCancelled())throw new IOException("已取消发送准备");
                int count=input.read(buffer);if(count<0)break;
                if(count>total-read)throw new IOException("来源文件在准备期间发生变化");
                read+=count;hash.update(buffer,0,count);long now=System.nanoTime();rate.update(read,(now-started)/1000000.0);
                if(task!=null&&task.preparation!=null&&(now-last>=TimeUnit.MILLISECONDS.toNanos(150)||read==total)){task.preparation.update((int)(read*100.0/Math.max(1,total)),rate.bytesPerSecond());last=now;}
            }
            if(read!=total)throw new IOException("来源文件在准备期间发生变化");
            if(task!=null&&task.isCancelled())throw new IOException("已取消发送准备");
            StringBuilder result=new StringBuilder();
            for(byte b:hash.digest())result.append(String.format(Locale.ROOT,"%02x",b&255));
            return result.toString();
        }
        catch(java.security.NoSuchAlgorithmException e){
            throw new IllegalStateException(e);
        }
        finally {if(task!=null)task.detachInput(input);}
    }

    void awaitSendSlot(Transfer task)throws IOException {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
        while(true){
            if(task.isCancelled())throw new IOException("已取消传输");
            synchronized (node.gate) {
                if (node.closed || node.udp == null || task.expectedEpoch != null && task.expectedEpoch != node.transportEpoch)
                    throw new LanNode.TransportUnavailableException("连接已变化，已发邀请保留");
                if (node.pending.size() < 64) return;
            }
            if (System.nanoTime() >= until) throw new LanNode.TransportUnavailableException("等待对方确认超时，已发邀请保留");
            try{Thread.sleep(25);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("发送等待已中断",e);}
        }
    }

    void checkOfferCapacity(int count)throws IOException {
        if(count==0)return;
        synchronized(StoredOffers.writer){Set<String> trim;Map<String,Offer> next;
            synchronized(node.gate){trim=capacityRemovals(count,Collections.emptySet());if(trim.isEmpty())return;next=new HashMap<>(node.offers);next.keySet().removeAll(trim);}
            saveOffers(next);synchronized(node.gate){node.offers.keySet().removeAll(trim);}
        }
    }

    Set<String> capacityRemovals(int count,Set<String> replaced)throws IOException {
            long now=System.nanoTime();
            Set<String> trim=new HashSet<>();
            List<Map.Entry<String,Offer>> completed=new ArrayList<>();
            for(Map.Entry<String,Offer> entry:node.offers.entrySet()){Offer offer=entry.getValue();if(!offer.activeSockets.isEmpty())continue;
                if(offer.expires<now)trim.add(entry.getKey());else if(isOfferCompleted(offer))completed.add(entry);}
            completed.sort((a,b)->Long.compare(b.getValue().expires,a.getValue().expires));
            for(int index=StoredOffers.COMPLETED_OFFER_CACHE;index<completed.size();index++)trim.add(completed.get(index).getKey());
            long waiting=node.offers.entrySet().stream().filter(entry->!trim.contains(entry.getKey())&&!replaced.contains(entry.getKey())&&!isOfferCompleted(entry.getValue())).count();
            if(waiting+count>node.pendingFileLimit)throw new IOException("待处理文件已达设置上限 "+node.pendingFileLimit+"，请处理已有任务或在设置中调大");
            return trim;
    }

    void scheduleDeliverySnapshot() {
        synchronized(StoredOffers.writer){if(node.closed||node.offersPersistingClosed||node.deliveryDirty)return;node.deliveryDirty=true;
            if(node.offerFlush==null)node.offerFlush=node.timer.schedule(this::flushOfferCompletions,LanNode.COMPLETED_OFFER_FLUSH_DELAY,TimeUnit.MILLISECONDS);
        }
    }

    void flushOfferCompletions() {
        synchronized(StoredOffers.writer) {
            if(node.offersPersistingClosed||node.unflushedOfferCompletions==0&&!node.completionJournalCleanupPending&&!node.deliveryDirty)return;
            try{saveOffers();}catch(IOException error){node.listener.error("文件完成快照保存失败，确认日志已保留："+error.getMessage());}
        }
    }

    void storeOfferCompletion(Offer offer)throws IOException {
        synchronized(StoredOffers.writer) {
            synchronized(node.gate){if(node.closed||offer.canceled||node.offers.get(offer.packet+":"+offer.id)!=offer||!node.security.isTrusted(offer.deviceId,offer.fingerprint))throw new IOException("文件授权已结束，保存确认未提交");}
            if(!offer.stored) {
                if(new File(node.dataRoot,"transfer-offer-completions.log").length()+256>StoredOffers.COMPLETION_JOURNAL_LIMIT)saveOffers();
                StoredOffers.appendCompletion(node.dataRoot,offer.packet,(int)offer.id,offer.sha256,
                    System.currentTimeMillis()+TimeUnit.NANOSECONDS.toMillis(offer.expires-System.nanoTime()),offer.deviceId,offer.fingerprint);
                synchronized(node.gate){offer.stored=true;}node.unflushedOfferCompletions++;
                if(node.unflushedOfferCompletions==1&&node.offerFlush==null)node.offerFlush=node.timer.schedule(this::flushOfferCompletions,LanNode.COMPLETED_OFFER_FLUSH_DELAY,TimeUnit.MILLISECONDS);
            }
            boolean allCompleted;long completedVersion;
            synchronized(node.gate){offer.percent=100;offer.state="对方已校验保存";completedVersion=++offer.progressVersion;allCompleted=node.offers.values().stream().allMatch(LanOfferStore::isOfferCompleted);}
            progress(offer,completedVersion,100,"对方已校验保存");
            if(node.unflushedOfferCompletions>=LanNode.COMPLETED_OFFER_FLUSH_COUNT||allCompleted)flushOfferCompletions();
        }
    }

    void saveOffers()throws IOException {saveOffers(node.offers);}

    void saveOffers(Map<String,Offer> snapshot)throws IOException {
        saveOffers(snapshot,null);
    }

    private void saveOffers(Map<String,Offer> snapshot,Map<String,Offer> cancellations)throws IOException {
        saveOffers(snapshot,cancellations,Collections.emptySet());
    }
    void saveRejections(Map<String,Offer> snapshot,List<Map.Entry<String,Offer>> refused)throws IOException {
        Map<String,Offer> cancellations; synchronized(node.gate){cancellations=new HashMap<>(canceledOffers);}
        Set<String> keys=new HashSet<>();
        for(Map.Entry<String,Offer> entry:refused){cancellations.put(entry.getKey(),entry.getValue());keys.add(entry.getKey());}
        saveOffers(snapshot,cancellations,keys);
    }
    private void saveOffers(Map<String,Offer> snapshot,Map<String,Offer> cancellations,Set<String> rejections)throws IOException {
        if(node.dataRoot==null)return;
        synchronized(StoredOffers.writer){long coveredLength=new File(node.dataRoot,"transfer-offer-completions.log").length();
        if(node.offersPersistingClosed)return;
        List<SnapshotRow> rows;Map<String,Offer> retainedCancellations=new HashMap<>();long wall=System.currentTimeMillis(),monotonic=System.nanoTime();
        synchronized(node.gate){
            (cancellations==null?canceledOffers:cancellations).entrySet().stream().filter(entry->entry.getValue().expires>monotonic)
                .sorted(Comparator.<Map.Entry<String,Offer>,Boolean>comparing(entry->entry.getValue().canceled)
                    .thenComparing((first,second)->Long.compare(second.getValue().expires,first.getValue().expires))).limit(StoredOffers.CANCELED_OFFER_CACHE)
                .forEach(entry->retainedCancellations.put(entry.getKey(),entry.getValue()));
            rows=new ArrayList<>(snapshot.size()+retainedCancellations.size());
            for(Offer offer:snapshot.values())rows.add(new SnapshotRow(offer,wall,monotonic,null));
            // 取消标记与剩余邀请原子提交，恢复时先剔除取消项，再解析文件来源。
            for(Map.Entry<String,Offer> entry:retainedCancellations.entrySet()) {
                String state=rejections.contains(entry.getKey())||"对方已拒绝".equals(entry.getValue().state)?"对方已拒绝":"已取消发送";
                rows.add(new SnapshotRow(entry.getValue(),wall,monotonic,state));
            }
        }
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
            IOException cleanupError=StoredOffers.write(new File(node.dataRoot,"transfer-offers.dat"),buffer.toByteArray(),coveredLength);
            synchronized(node.gate){canceledOffers.clear();canceledOffers.putAll(retainedCancellations);}
            node.completionJournalCleanupPending=cleanupError!=null;
            node.deliveryDirty=false;
            node.unflushedOfferCompletions=0;if(node.offerFlush!=null){node.offerFlush.cancel(false);node.offerFlush=null;}
            if(cleanupError!=null)node.listener.error("文件快照已保存，确认日志待下次清理："+cleanupError.getMessage());
        }
    }

    static void cancelStoredOffers(File root,String peerId,Collection<Long> packets)throws IOException {
        StoredOffers.cancel(root,peerId,packets);
    }

    void restoreOutgoingStates(Map<String,String> states)throws IOException {
        boolean restored=false;
        synchronized(StoredOffers.writer){synchronized(node.gate){
            Iterator<Offer> offers=node.offers.values().iterator();
            while(offers.hasNext()){
                Offer offer=offers.next();
                String state=states.get(offer.peer.id()+"/"+offer.packet+"/"+offer.id+"/true");
                if(("已取消发送".equals(state)||"对方已拒绝".equals(state))&&!isOfferCompleted(offer)){
                    offers.remove();offer.canceled=true;offer.state=state;
                    canceledOffers.put(offer.packet+":"+offer.id,offer);restored=true;continue;
                }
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

    void replayCompletedOutgoingStates() {
        List<Offer> saved=new ArrayList<>();synchronized(node.gate){for(Offer offer:node.offers.values())if(offer.stored)saved.add(offer);}
        for(Offer offer:saved)node.listener.fileProgress(offer.peer,offer.packet,offer.id,100,"对方已校验保存",0);
    }

    void restoreOffers()throws IOException {
        byte[] bytes=StoredOffers.read(new File(node.dataRoot,"transfer-offers.dat"));
        if(bytes==null)return;
        Map<String,StoredOffers.Completion> completed=StoredOffers.readCompletions(node.dataRoot);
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
                o.peer=new Peer(LanNode.endpoint(in.readUTF()),in.readUTF(),in.readUTF(),in.readUTF(),in.readUTF());
                o.peer.conversationId=in.readUTF();
                o.peer.deviceId=o.deviceId;
                o.peer.fingerprint=o.fingerprint;
                if(until<=System.currentTimeMillis()||!node.security.isTrusted(o.deviceId,o.fingerprint)||!SecureIdentity.validFingerprint(o.sha256))continue;
                if(format==1||!origin.startsWith("uri:"))o.file=new File(origin);
                o.expires=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.min(TimeUnit.DAYS.toMillis(7),until-System.currentTimeMillis()));
                node.offers.put(o.packet+":"+o.id,o);
                node.sequence.accumulateAndGet(o.packet,Math::max);
            }
            Map<String,StoredOfferState> states=StoredOffers.readOfferStates(in);
            for(Map.Entry<String,StoredOfferState> entry:states.entrySet()){
                Offer offer=node.offers.get(entry.getKey());
                if(offer!=null){
                    StoredOfferState state=entry.getValue();
                    offer.state=state.state;
                    offer.percent=state.percent;
                    offer.stored="对方已校验保存".equals(state.state);
                    offer.storedMessageState=state.messageState;
                }
            }
        }
        Iterator<Offer> restoredCancellations=node.offers.values().iterator();
        while(restoredCancellations.hasNext()){
            Offer offer=restoredCancellations.next();
            if("已取消发送".equals(offer.state)||"对方已拒绝".equals(offer.state)){
                restoredCancellations.remove();offer.canceled=true;canceledOffers.put(offer.packet+":"+offer.id,offer);
            }
        }
        for(Map.Entry<String,StoredOffers.Completion> entry:completed.entrySet()) {
            Offer offer=node.offers.get(entry.getKey());StoredOffers.Completion completion=entry.getValue();
            if(offer==null||!offer.sha256.equals(completion.sha256)||!offer.deviceId.equals(completion.deviceId)||!offer.fingerprint.equals(completion.fingerprint))continue;
            offer.stored=true;offer.state="对方已校验保存";offer.percent=100;
            long remaining=Math.min(TimeUnit.DAYS.toMillis(7),completion.expires-System.currentTimeMillis());
            if(remaining>0)offer.expires=Math.max(offer.expires,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(remaining));
        }
        Iterator<Offer> restored=node.offers.values().iterator();
        while(restored.hasNext()) {
            Offer offer=restored.next();
            try {
                if(offer.file==null){if(node.sourceResolver==null)throw new IOException("文件来源不可用");offer.source=node.sourceResolver.resolve(offer.storedOrigin.substring(4));}
                offer.sourceMissing=!sourceUnchanged(offer);
            } catch(IOException|SecurityException error){offer.sourceMissing=true;}
            if(offer.sourceMissing&&!offer.stored){restored.remove();node.listener.fileProgress(offer.peer,offer.packet,offer.id,0,"文件已删除或不可用",0);}
        }
        if(new File(node.dataRoot,"transfer-offer-completions.log").length()>0)saveOffers();
    }

    Message sendFiles(Peer peer,List<File> paths,Map<String,String> relatives)throws IOException{return sendMessage(peer,"",paths,null,relatives);}

    Message sendSources(Peer peer,List<Source> sources)throws IOException {
        return sendSources(peer,sources,null);
    }
    Message sendSources(Peer peer,List<Source> sources,Transfer task)throws IOException {
        return sendSources(peer,sources,task,null);
    }
    Message sendSources(Peer peer,List<Source> sources,Transfer task,Message reply)throws IOException {
        int epoch;
        Pending item;
        synchronized (node.gate) {
            epoch = task != null && task.expectedEpoch != null ? task.expectedEpoch : node.transportEpoch;
            item = new Pending(peer);
            item.requireTrust = task != null && task.requireTrust || node.isPeerTrusted(peer);
        }
        node.sessions.requireSecurePeer(item.deviceId,item.fingerprint);
        if(sources.isEmpty()||sources.size()>Protocol.MAX_ATTACHMENTS_PER_MESSAGE)throw new IOException("每批请选择 1–20 个文件");
        Message m=new Message();
        m.number=node.sequence.incrementAndGet();
        m.time=System.currentTimeMillis();
        m.outgoing=true;
        m.text="";
        m.state="等待确认";
        applyReply(m,peer,reply);
        Map<String,Offer> additions=new HashMap<>();
        for(Source source:sources){
            if(!Protocol.safeName(source.name())||source.size()<0)throw new IOException("文件元数据无效");
            int id=m.files.size();
            if(task!=null&&task.preparation!=null)task.preparation.stage("正在准备"+(sources.size()>1?"（"+(id+1)+"/"+sources.size()+"）":""));
            String hash=hashSource(source,task);
            Protocol.Attachment file=new Protocol.Attachment(id,source.name(),source.size(),source.modified()/1000);
            file.relativePath=source.relativePath();if(file.relativePath!=null&&!Protocol.safeRelativePath(file.relativePath))throw new IOException("文件夹相对路径无效");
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
            o.verifiedSource=true;
            additions.put(m.number+":"+id,o);
        }
        item.message=m;
        item.bytes=Protocol.encode(m.number,node.login,node.host,Protocol.MESSAGE|Protocol.CHECK|Protocol.UTF8|Protocol.FILE,"",Protocol.files(m.files),node.deviceId,null,
            node.security.fingerprint,m.replyOutgoing?node.deviceId:peer.deviceId,m.replyPacket);
        item.last=System.nanoTime();
        return publishMessage(item,additions,false,epoch,()->task==null||!task.isCancelled());
    }

    boolean sourceUnchanged(Offer o)throws IOException {
        if(o.source==null)return o.file.isFile()&&o.file.length()==o.size&&o.file.lastModified()==o.modified;
        Source current=node.sourceResolver==null?o.source:node.sourceResolver.resolve(o.source.key());
        return current.size()==o.size&&current.modified()==o.modified;
    }

    Message retryMessage(Peer peer,Message original,int epoch,boolean requireTrust) throws IOException {
        return retryMessage(peer,original,epoch,requireTrust,()->!requireTrust||peer.online);
    }

    Message retryMessage(Peer peer,Message original,int epoch,boolean requireTrust,java.util.function.BooleanSupplier valid) throws IOException {
        Pending item;
        synchronized(node.gate) {
            if (!original.canRetry() || node.pending.containsKey(original.number))
                throw new IOException("此消息正在发送或已送达");
            if (original.textRecipient != null && !original.textRecipient.equals(peer.deviceId + "/" + peer.fingerprint))
                throw new SecureIdentity.TrustException("原消息的目标设备身份已变化");
            item = new Pending(peer);
            item.requireTrust = requireTrust || original.textRecipient != null;
        }
        node.sessions.requireSecurePeer(item.deviceId,item.fingerprint);
        Message m=original.copy();m.state="等待确认";
        synchronized(node.gate){for(Protocol.Attachment file:m.files){
            Offer canceled=canceledOffers.get(m.number+":"+file.id);
            if(canceled!=null&&canceled.peer.id().equals(peer.id()))m.canceledFileIds.add(file.id);
        }}
        List<Protocol.Attachment> retryFiles=new ArrayList<>();
        for(Protocol.Attachment file:m.files)if(!m.canceledFileIds.contains(file.id))retryFiles.add(file);
        if(m.text.trim().isEmpty()&&retryFiles.isEmpty())throw new IOException("这条消息的附件已全部取消，无需重发");
        Map<String,Offer> additions=new HashMap<>();
        if(!retryFiles.isEmpty()&&m.localPaths.size()!=m.files.size())throw new IOException("原文件不可访问或已改变，请重新选择原文件发送");
        for(int index=0;index<m.files.size();index++) {
            Protocol.Attachment attachment=m.files.get(index);
            if(m.canceledFileIds.contains(attachment.id))continue;
            Offer existing;synchronized(node.gate){existing=node.offers.get(m.number+":"+attachment.id);
                if(isOfferCompleted(existing)&&item.deviceId.equals(existing.deviceId)&&item.fingerprint.equals(existing.fingerprint)&&Objects.equals(attachment.sha256,existing.sha256))continue;}
            String origin=m.localPaths.get(index);Offer offer=new Offer();String hash;
            try {
                boolean reuse=existing!=null&&existing.verifiedSource&&!existing.canceled&&!existing.sourceMissing&&existing.expires>=System.nanoTime()
                    &&item.deviceId.equals(existing.deviceId)&&item.fingerprint.equals(existing.fingerprint)&&Objects.equals(existing.sha256,attachment.sha256)&&Objects.equals(origin,existing.storedOrigin);
                if(origin.startsWith("uri:")) {
                    if(node.sourceResolver==null)throw new IOException("文件来源不可用");
                    offer.source=node.sourceResolver.resolve(origin.substring(4));
                    offer.size=offer.source.size();offer.modified=offer.source.modified();
                    reuse=reuse&&offer.size==existing.size&&offer.modified==existing.modified&&existing.source!=null&&existing.source.verifiedUnchanged();
                    hash=reuse?existing.sha256:hashSource(offer.source);
                } else {
                    offer.file=new File(origin);
                    if(!offer.file.isFile())throw new IOException("文件不存在");
                    offer.size=offer.file.length();offer.modified=offer.file.lastModified();
                    reuse=reuse&&offer.size==existing.size&&offer.modified==existing.modified&&node.dataRoot!=null
                        &&offer.file.getCanonicalPath().startsWith(new File(node.dataRoot,"offers").getCanonicalPath()+File.separator);
                    if(reuse)try(InputStream ignored=new FileInputStream(offer.file)){hash=existing.sha256;}else hash=SecureIdentity.hashFile(offer.file);
                }
                if(offer.size!=attachment.size || !SecureIdentity.validFingerprint(attachment.sha256) || !hash.equals(attachment.sha256) || !sourceUnchanged(offer))throw new IOException("文件已改变");
            } catch(IOException|SecurityException e) { throw new IOException("原文件不可访问或已改变，请重新选择原文件发送",e); }
            offer.storedOrigin=origin;offer.expires=System.nanoTime()+TimeUnit.DAYS.toNanos(7);
            offer.peer=peer;offer.message=m;offer.packet=m.number;offer.id=attachment.id;
            offer.deviceId=item.deviceId;offer.fingerprint=item.fingerprint;offer.sha256=hash;offer.verifiedSource=true;
            additions.put(m.number+":"+attachment.id,offer);
        }
        item.message=m;
        item.bytes=Protocol.encode(m.number,node.login,node.host,Protocol.MESSAGE|Protocol.CHECK|Protocol.UTF8|(retryFiles.isEmpty()?0:Protocol.FILE),
            m.text,retryFiles.isEmpty()?null:Protocol.files(retryFiles),node.deviceId,null,node.security.fingerprint,m.replyOutgoing?node.deviceId:peer.deviceId,m.replyPacket);
        item.last=System.nanoTime();
        return publishMessage(item,additions,true,epoch,valid);
    }

    Message sendMessage(Peer peer,String text,List<File> paths,Message original) throws IOException {
        return sendMessage(peer,text,paths,original,Collections.emptyMap());
    }

    Message sendMessage(Peer peer,String text,List<File> paths,Message original,Map<String,String> relatives) throws IOException {
        return sendMessage(peer,text,paths,original,relatives,null);
    }
    Message sendMessage(Peer peer,String text,List<File> paths,Message original,Map<String,String> relatives,Transfer task) throws IOException {
        return sendMessage(peer,text,paths,original,relatives,task,null);
    }
    Message sendMessage(Peer peer,String text,List<File> paths,Message original,Map<String,String> relatives,Transfer task,Message reply) throws IOException {
        if (text==null) text="";
        if (text.indexOf('\0')>=0 || (text.trim().isEmpty() && paths.isEmpty())) throw new IOException("请输入消息或选择文件");
        if (paths.size()>Protocol.MAX_ATTACHMENTS_PER_MESSAGE) throw new IOException("每次最多发送 20 个文件");
        Pending item;
        // 发现报文可以更新联系人，但已发内容与授权必须固定在本次发送的接收地址。
        int epoch;
        synchronized (node.gate) {
            epoch = task != null && task.expectedEpoch != null ? task.expectedEpoch : node.transportEpoch;
            item = new Pending(peer);
            item.requireTrust = task != null && task.requireTrust || node.isPeerTrusted(peer);
        }
        node.sessions.requireSecurePeer(item.deviceId,item.fingerprint);
        Message m=new Message(); m.number=node.sequence.incrementAndGet(); m.time=System.currentTimeMillis(); m.text=text; m.state="等待确认"; m.outgoing=true;
        applyReply(m,peer,reply);
        if(original!=null) { m.number=original.number;m.time=original.time; }
        Map<String,Offer> additions=new HashMap<>();
        for (File file:paths) {
            if (!file.isFile() || !Protocol.safeName(file.getName())) throw new IOException("文件不可读、名称不安全或过长");
            int id=m.files.size(); m.files.add(new Protocol.Attachment(id,file.getName(),file.length(),file.lastModified()/1000));
            if(task!=null&&task.preparation!=null)task.preparation.stage("正在准备"+(paths.size()>1?"（"+(id+1)+"/"+paths.size()+"）":""));
            String hash;try(InputStream input=new FileInputStream(file)){hash=hashInput(input,file.length(),task);}m.files.get(id).sha256=hash;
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
            o.deviceId=item.deviceId;o.fingerprint=item.fingerprint;o.sha256=hash;o.verifiedSource=true;
        }
        byte[] bytes=Protocol.encode(m.number,node.login,node.host,Protocol.MESSAGE|Protocol.CHECK|Protocol.UTF8|(paths.isEmpty()?0:Protocol.FILE),text,
            paths.isEmpty()?null:Protocol.files(m.files),node.deviceId,null,node.security.fingerprint,m.replyOutgoing?node.deviceId:peer.deviceId,m.replyPacket);
        item.message=m;item.bytes=bytes;item.last=System.nanoTime();
        return publishMessage(item,additions,original!=null,epoch,()->task==null||!task.isCancelled());
    }
    private void applyReply(Message message,Peer peer,Message reference) {
        if(reference==null)return;
        message.replyPacket=reference.number;message.replyOutgoing=reference.outgoing;message.replySender=reference.outgoing?node.nickname:peer.name;
        String preview=reference.text==null?"":reference.text;if(preview.trim().isEmpty())preview=String.join("、",reference.files.stream().map(file->file.name).collect(java.util.stream.Collectors.toList()));
        message.replyPreview=Protocol.prefix(preview.replace('\r',' ').replace('\n',' '),120);
    }

    Message publishMessage(Pending item,Map<String,Offer> additions,boolean retry,int epoch)throws IOException {
        return publishMessage(item,additions,retry,epoch,()->true);
    }

    Message publishMessage(Pending item,Map<String,Offer> additions,boolean retry,int epoch,java.util.function.BooleanSupplier valid)throws IOException {
        Message message=item.message;
        synchronized(StoredOffers.writer) {
            Map<String,Offer> next=null;Set<String> trim=Collections.emptySet();
            synchronized(node.gate) {
                if (node.closed || node.udp == null || node.transportEpoch != epoch)
                    throw new LanNode.TransportUnavailableException("网络已变化，未提交发送");
                if (!valid.getAsBoolean()) throw new IOException("消息已变化，未提交发送");
                if(!Objects.equals(item.deviceId,item.peer.deviceId)||!Objects.equals(item.fingerprint,item.peer.fingerprint))throw new IOException("联系人身份已变化，未提交发送");
                if(item.requireTrust&&!node.security.isTrusted(item.deviceId,item.fingerprint))throw new IOException("设备信任已撤销，未提交发送");
                if(node.pending.containsKey(message.number))throw new IOException("此消息正在发送或已送达");
                if(retry&&additions.keySet().stream().anyMatch(canceledOffers::containsKey))throw new IOException("附件已取消，请重新重试其余内容");
                if(node.pending.size()>=256)throw new IOException("等待送达的消息过多，请等待对方上线后继续");
                if(!additions.isEmpty()){
                    if(retry)additions.entrySet().removeIf(entry->isOfferCompleted(node.offers.get(entry.getKey())));
                    trim=capacityRemovals(additions.size(),additions.keySet());
                    next=new HashMap<>(node.offers);next.keySet().removeAll(trim);next.putAll(additions);
                }
            }
            if(next!=null)saveOffers(next);
            if(node.closed){if(next!=null)saveOffers();throw new IOException("发送服务已关闭");}
            Message notification=message.copy();
            synchronized (node.gate) {
                if (message.files.isEmpty() && (!valid.getAsBoolean() || node.closed || node.transportEpoch != epoch))
                    throw new IOException("消息或网络已变化，未提交发送");
                node.offers.keySet().removeAll(trim);
                node.offers.putAll(additions);
                node.pending.put(message.number, item);
            }
            node.listener.message(item.peer,notification,retry);
            node.sessions.schedulePending();return message.copy();
        }
    }

    void progress(Offer offer,long version,int percent,String state) {
        progress(offer,version,percent,state,0);
    }

    void progress(Offer offer,long version,int percent,String state,double bytesPerSecond) {
        synchronized(node.gate) {
            if(version!=offer.progressVersion)return;
            if(isOfferCompleted(offer)&&!"对方已校验保存".equals(state)) {
                if("发送中".equals(state))state=TransferStage.REPLAY_SENDING;
                else if(TransferStage.AWAITING_SAVE.equals(state))state=TransferStage.REPLAY_AWAITING_SAVE;
                else if("传输中断或保存确认未送达".equals(state))state=TransferStage.REPLAY_INTERRUPTED;
                else return;
            } else { offer.percent=percent;offer.state=state; }
        }
        if(!node.closed)node.listener.fileProgress(offer.peer,offer.packet,offer.id,percent,state,bytesPerSecond);
    }

    void endOffer(Offer offer,String state) {int percent;long version;synchronized(node.gate){if(isOfferCompleted(offer))return;percent=offer.percent;version=++offer.progressVersion;}progress(offer,version,percent,state);}

    boolean offering(String peer,long packet,long file) {
        synchronized(node.gate) {Offer offer=node.offers.get(packet+":"+file);return !node.closed&&offer!=null&&offer.peer.id().equals(peer)&&offer.expires>=System.nanoTime();}
    }

    void revokeOffers() throws IOException {
        List<Offer> revoked;
        synchronized(StoredOffers.writer){synchronized(node.gate) {
            // 已接入的文件连接可能正在读副本，不能先删文件再中断对端。
            if(!node.connections.isEmpty()) throw new IOException("仍有文件连接，请待传输结束后清理发送缓存");
        }saveOffers(Collections.emptyMap());
        synchronized(node.gate){revoked=new ArrayList<>(node.offers.values());for(Offer offer:revoked)offer.canceled=true;node.offers.clear();}}
        for(Offer offer:revoked)endOffer(offer,"邀请已撤销");
    }

    boolean isOffered(File file) {
        synchronized(node.gate) { for(Offer offer:node.offers.values()) if(file.equals(offer.file)&&offer.expires>=System.nanoTime()) return true; return false; }
    }

    static final class SnapshotRow {
        final long packet, size, modified, expires;
        final int id, percent;
        final String origin, device, fingerprint, sha, address, login, host, name, group, peer;
        final String state, messageState;

        SnapshotRow(Offer offer, long wall, long monotonic, String terminalState) {
            packet = offer.packet;
            id = (int) offer.id;
            origin = offer.storedOrigin;
            size = offer.size;
            modified = offer.modified;
            expires = wall + TimeUnit.NANOSECONDS.toMillis(offer.expires - monotonic);
            device = offer.deviceId;
            fingerprint = offer.fingerprint;
            sha = offer.sha256;
            InetSocketAddress endpoint = offer.peer.endpoint;
            address = endpoint.getAddress().getHostAddress() + ":" + endpoint.getPort();
            login = offer.peer.login;
            host = offer.peer.host;
            name = offer.peer.name;
            group = offer.peer.group;
            peer = offer.peer.id();
            state = terminalState != null ? terminalState : offer.stored ? "对方已校验保存" : offer.state;
            percent = offer.stored ? 100 : offer.percent;
            messageState = offer.message == null ? offer.storedMessageState : offer.message.state;
        }
    }

    void handleRelease(Protocol.Packet p) throws IOException {
        synchronized (StoredOffers.writer) {
            if (!node.security.isTrusted(p.deviceId, p.fingerprint)) return;
            if (p.body.startsWith("stored:")) {
                String[] fields = p.body.substring(7).split(":", -1);
                if (fields.length != 3 || !fields[0].matches("[0-9]+")
                        || !fields[1].matches("[0-9]+") || !SecureIdentity.validFingerprint(fields[2])) {
                    return;
                }
                long packet;
                int id;
                try {
                    packet = Long.parseLong(fields[0]);
                    id = Integer.parseInt(fields[1]);
                } catch (NumberFormatException ignored) {
                    return;
                }
                if (packet <= 0) return;
                Offer offer;
                synchronized (node.gate) {
                    offer = node.offers.get(packet + ":" + id);
                }
                if (offer != null && !offer.stored && !offer.canceled
                        && Objects.equals(offer.deviceId, p.deviceId)
                        && Objects.equals(offer.fingerprint, p.fingerprint)
                        && offer.sha256.equals(fields[2])) {
                    storeOfferCompletion(offer);
                }
                return;
            }
            long packet;
            Integer rejectedFileId = null;
            if (p.body.startsWith("reject:")) {
                String[] fields = p.body.substring(7).split(":", -1);
                if (fields.length != 2 || !fields[0].matches("[0-9]+") || !fields[1].matches("[0-9]+")) {
                    return;
                }
                try {
                    packet = Long.parseLong(fields[0]);
                    rejectedFileId = Integer.parseInt(fields[1]);
                } catch (NumberFormatException ignored) {
                    return;
                }
                if (packet <= 0) return;
            } else {
                try {
                    packet = Long.parseLong(p.body);
                } catch (NumberFormatException ignored) {
                    return;
                }
            }
            List<Map.Entry<String, Offer>> refused = new ArrayList<>();
            Map<String, Offer> remaining;
            synchronized (node.gate) {
                for (Map.Entry<String, Offer> entry : node.offers.entrySet()) {
                    Offer offer = entry.getValue();
                    if (offer.packet == packet
                            && (rejectedFileId == null || offer.id == rejectedFileId)
                            && Objects.equals(offer.deviceId, p.deviceId)
                            && Objects.equals(offer.fingerprint, p.fingerprint)
                            && !isOfferCompleted(offer)) {
                        refused.add(entry);
                    }
                }
                if (refused.isEmpty()) return;
                remaining = new HashMap<>(node.offers);
                for (Map.Entry<String, Offer> entry : refused) remaining.remove(entry.getKey());
            }
            saveRejections(remaining, refused);
            for (Map.Entry<String, Offer> entry : refused) {
                Offer offer = entry.getValue();
                List<Socket> sockets;
                long version;
                int percent;
                synchronized (node.gate) {
                    node.offers.remove(entry.getKey());
                    offer.canceled = true;
                    offer.state = "对方已拒绝";
                    version = ++offer.progressVersion;
                    percent = offer.percent;
                    sockets = new ArrayList<>(offer.activeSockets);
                    offer.activeSockets.clear();
                    offer.activeStreams.clear();
                }
                for (Socket socket : sockets) LanNode.closeSocket(socket);
                progress(offer, version, percent, "对方已拒绝");
            }
        }
    }
}
