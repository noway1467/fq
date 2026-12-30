package org.feiqlight.android.core;

import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import org.feiqlight.android.core.LanNode.Message;
import org.feiqlight.android.core.LanNode.Offer;
import org.feiqlight.android.core.LanNode.Peer;

final class StoredOffers {
    private StoredOffers() { }
    private static final Object storedOffersGate=new Object();
    static final Object writer=new Object();
    static final int OFFER_STATES_MARKER=0x46515331;
    static final class StoredOfferState {
        final String state,messageState;
        final int percent;
        StoredOfferState(String state,int percent,String messageState){this.state=state;this.percent=percent;this.messageState=messageState;}
    }
    private static final class StoredOfferSpan {
        final int start,length;
        final long packet,file;
        final String peer,sha256,deviceId,fingerprint;
        StoredOfferSpan(int start,int length,long packet,long file,String peer,String sha256,String deviceId,String fingerprint){this.start=start;this.length=length;this.packet=packet;this.file=file;this.peer=peer;this.sha256=sha256;this.deviceId=deviceId;this.fingerprint=fingerprint;}
    }

    static final int COMPLETION_JOURNAL_LIMIT=256*1024;
    static final class Completion {
        final String sha256,deviceId,fingerprint;
        final long expires;
        Completion(String sha256,long expires,String deviceId,String fingerprint){this.sha256=sha256;this.expires=expires;this.deviceId=deviceId;this.fingerprint=fingerprint;}
    }
    private static File completionFile(File root){return new File(root,"transfer-offer-completions.log");}
    static void appendCompletion(File root,long packet,int file,String sha256,long expires,String deviceId,String fingerprint)throws IOException {
        synchronized(storedOffersGate) {
            File journal=completionFile(root);
            byte[] entry=(packet+":"+file+":"+expires+":"+sha256+":"+deviceId+":"+fingerprint+"\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            if(journal.length()+entry.length>COMPLETION_JOURNAL_LIMIT)throw new IOException("文件完成确认日志已达上限，请先保存任务快照");
            // STORED 必须先同步写入小日志，合并快照期间崩溃也不会把已完成文件重新计入待处理额度。
            try(RandomAccessFile output=new RandomAccessFile(journal,"rw")) {
                long end=output.length();
                if(end>0) {
                    output.seek(end-1);
                    if(output.read()!='\n') {
                        while(end>0){output.seek(--end);if(output.read()=='\n'){end++;break;}}
                        output.setLength(end);
                    }
                }
                output.seek(output.length());output.write(entry);output.getFD().sync();
            }
        }
    }
    static Map<String,Completion> readCompletions(File root)throws IOException {
        synchronized(storedOffersGate) {
            File journal=completionFile(root);Map<String,Completion> completed=new HashMap<>();
            if(!journal.isFile()||journal.length()==0)return completed;
            if(journal.length()>COMPLETION_JOURNAL_LIMIT)throw new IOException("文件完成确认日志过大");
            byte[] bytes=Files.readAllBytes(journal.toPath());int complete=bytes.length;
            while(complete>0&&bytes[complete-1]!='\n')complete--;
            String text=new String(bytes,0,complete,java.nio.charset.StandardCharsets.US_ASCII);
            String[] lines=text.split("\n",-1);
            for(int index=0;index<lines.length-1;index++) {
                String line=lines[index];
                String[] fields=line.split(":",-1);
                if(fields.length!=6||!fields[0].matches("[0-9]+")||!fields[1].matches("[0-9]+")||!fields[2].matches("[0-9]+")||!SecureIdentity.validFingerprint(fields[3])||
                    Protocol.normalizeDeviceId(fields[4])==null||!SecureIdentity.validFingerprint(fields[5]))throw new IOException("文件完成确认日志损坏");
                try {
                    long packet=Long.parseLong(fields[0]),expires=Long.parseLong(fields[2]);int file=Integer.parseInt(fields[1]);
                    completed.put(packet+":"+file,new Completion(fields[3],expires,Protocol.normalizeDeviceId(fields[4]),fields[5]));
                }catch(NumberFormatException error){throw new IOException("文件完成确认日志编号无效",error);}
            }
            return completed;
        }
    }

    static final int COMPLETED_OFFER_CACHE=1000,CANCELED_OFFER_CACHE=2048,MAX_STORED_OFFERS=LanNode.MAX_FILE_LIMIT+COMPLETED_OFFER_CACHE+CANCELED_OFFER_CACHE+8;
    static boolean isCompletedState(String state){return "已发送（非保存确认）".equals(state)||"对方已校验保存".equals(state);}

    static byte[] read(File saved) throws IOException {
        synchronized (storedOffersGate) {
            if (!saved.isFile()) return null;
            if (saved.length() > 64*1024*1024) throw new IOException("文件任务记录过大");
            return Files.readAllBytes(saved.toPath());
        }
    }

    static IOException write(File saved, byte[] contents,long coveredLength) throws IOException {
        synchronized (writer) {
            SecureIdentity.atomic(saved, contents);
            File journal=completionFile(saved.getParentFile());
            // 快照原子提交后才清日志；在这两步之间崩溃，恢复时重放相同记录仍是安全的。
            try {
                synchronized(storedOffersGate){if(coveredLength>0&&journal.isFile()&&journal.length()==coveredLength)
                    try(FileOutputStream output=new FileOutputStream(journal)){output.getFD().sync();}}
            }catch(IOException error){return error;}
            return null;
        }
    }

    static Map<String,StoredOfferState> readOfferStates(DataInputStream input)throws IOException {
        Map<String,StoredOfferState> states=new HashMap<>();
        if(input.available()==0)return states;
        if(input.readInt()!=OFFER_STATES_MARKER)throw new IOException("文件任务状态格式无效");
        int count=input.readInt();if(count<0||count>MAX_STORED_OFFERS)throw new IOException("文件任务状态数量无效");
        for(int index=0;index<count;index++){
            long packet=input.readLong();
            int file=input.readInt();
            String state=input.readUTF();
            int percent=input.readInt();
            String messageState=input.readUTF();
            if(percent<0||percent>100)throw new IOException("文件任务进度无效");
            states.put(packet+":"+file,new StoredOfferState(state,percent,messageState));
        }
        if(input.read()!=-1)throw new IOException("文件任务状态含有多余数据");
        return states;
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

    static boolean revoked(String state) {
        return "原附件已改变".equals(state) || "已取消发送".equals(state) || "对方已拒绝".equals(state);
    }

    static Map<Integer, String> confirmedResults(LanNode node, Map<String, Offer> canceledOffers,
            String peerId, long packet) {
        Map<Integer, String> results = new HashMap<>();
        synchronized (node.gate) {
            for (Offer offer : canceledOffers.values()) {
                if (offer.packet == packet && offer.peer.id().equals(peerId)) {
                    results.put((int) offer.id, offer.state);
                }
            }
            for (Offer offer : node.offers.values()) {
                if (offer.packet == packet && offer.stored && offer.peer.id().equals(peerId)) {
                    results.put((int) offer.id, "对方已校验保存");
                }
            }
        }
        return results;
    }

    static boolean reconcileHistory(LanNode node, Map<String, Offer> canceledOffers, Map<String, String> states) {
        boolean restored = false;
        synchronized (node.gate) {
            Iterator<Offer> offers = node.offers.values().iterator();
            while (offers.hasNext()) {
                Offer offer = offers.next();
                String batch = offer.peer.id() + "/" + offer.packet;
                String state = states.get(batch + "/" + offer.id + "/true");
                if (offer.stored) continue;
                if ("对方已校验保存".equals(state)) {
                    offer.stored = true;
                    offer.state = state;
                    offer.percent = 100;
                } else if (revoked(state) || Message.SOURCE_CHANGED.equals(states.get(batch))
                        || "已取消发送".equals(states.get(batch))) {
                    offers.remove();
                    offer.canceled = true;
                    offer.state = revoked(state) ? state : "已取消发送";
                    canceledOffers.put(offer.packet + ":" + offer.id, offer);
                } else if ((offer.state == null || offer.state.isEmpty()) && state != null) {
                    offer.state = state;
                    if (isCompletedState(state)) offer.percent = 100;
                } else continue;
                restored = true;
            }
        }
        return restored;
    }

    static List<SnapshotRow> snapshot(Map<String, Offer> offers, Map<String, Offer> cancellations,
            Set<String> rejections, Map<String, Offer> retained) {
        long wall = System.currentTimeMillis();
        long monotonic = System.nanoTime();
        cancellations.entrySet().stream().filter(entry -> entry.getValue().expires > monotonic)
                .sorted(Comparator.<Map.Entry<String, Offer>, Boolean>comparing(entry -> entry.getValue().canceled)
                        .thenComparing((first, second) -> Long.compare(second.getValue().expires, first.getValue().expires)))
                .limit(CANCELED_OFFER_CACHE)
                .forEach(entry -> retained.put(entry.getKey(), entry.getValue()));
        List<SnapshotRow> rows = new ArrayList<>(offers.size() + retained.size());
        for (Offer offer : offers.values()) rows.add(new SnapshotRow(offer, wall, monotonic, null));
        // 取消标记与剩余邀请原子提交，恢复时先剔除取消项，再解析文件来源。
        for (Map.Entry<String, Offer> entry : retained.entrySet()) {
            String state = entry.getValue().state;
            if (rejections.contains(entry.getKey())) state = "对方已拒绝";
            else if (!revoked(state)) state = "已取消发送";
            rows.add(new SnapshotRow(entry.getValue(), wall, monotonic, state));
        }
        return rows;
    }

    static ByteArrayOutputStream encodeSnapshot(List<SnapshotRow> rows) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeInt(2);
            out.writeInt(rows.size());
            for (SnapshotRow row : rows) {
                out.writeLong(row.packet);
                out.writeInt(row.id);
                out.writeUTF(row.origin);
                out.writeLong(row.size);
                out.writeLong(row.modified);
                out.writeLong(row.expires);
                out.writeUTF(row.device);
                out.writeUTF(row.fingerprint);
                out.writeUTF(row.sha);
                out.writeUTF(row.address);
                out.writeUTF(row.login);
                out.writeUTF(row.host);
                out.writeUTF(row.name);
                out.writeUTF(row.group);
                out.writeUTF(row.peer);
            }
            out.writeInt(OFFER_STATES_MARKER);
            out.writeInt(rows.size());
            for (SnapshotRow row : rows) {
                out.writeLong(row.packet);
                out.writeInt(row.id);
                out.writeUTF(row.state == null ? "" : row.state);
                out.writeInt(row.percent);
                out.writeUTF(row.messageState == null ? "" : row.messageState);
            }
        }
        if (buffer.size() > 64 * 1024 * 1024) throw new IOException("文件邀请记录过大，请先处理待发送文件");
        return buffer;
    }

    // 启动时先合入完成日志，再判断消息级终止，避免把同批已保存项算作取消。
    static boolean readSnapshot(LanNode node, Map<String, Offer> canceled) throws IOException {
        byte[] bytes = read(new File(node.dataRoot, "transfer-offers.dat"));
        if (bytes == null) return false;
        Map<String, Completion> completed = readCompletions(node.dataRoot);
        Map<String, StoredOfferState> states;
        Set<Long> stopped = new HashSet<>();
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            int format = in.readInt();
            if (format != 1 && format != 2) throw new IOException("文件任务版本不支持");
            int count = in.readInt();
            if (count < 0 || count > MAX_STORED_OFFERS) throw new IOException("文件任务数量无效");
            for (int i = 0; i < count; i++) {
                Offer offer = new Offer();
                offer.packet = in.readLong();
                offer.id = in.readInt();
                offer.storedOrigin = in.readUTF();
                offer.size = in.readLong();
                offer.modified = in.readLong();
                long until = in.readLong();
                offer.deviceId = in.readUTF();
                offer.fingerprint = in.readUTF();
                offer.sha256 = in.readUTF();
                String key = offer.packet + ":" + offer.id;
                Completion completion = completed.get(key);
                if (completion != null && offer.sha256.equals(completion.sha256)
                        && offer.deviceId.equals(completion.deviceId) && offer.fingerprint.equals(completion.fingerprint)) {
                    until = Math.max(until, completion.expires);
                    offer.stored = true;
                }
                offer.peer = new Peer(LanNode.endpoint(in.readUTF()), in.readUTF(), in.readUTF(), in.readUTF(), in.readUTF());
                offer.peer.conversationId = in.readUTF();
                offer.peer.deviceId = offer.deviceId;
                offer.peer.fingerprint = offer.fingerprint;
                long remaining = until - System.currentTimeMillis();
                if (remaining <= 0 || !node.security.isTrusted(offer.deviceId, offer.fingerprint)
                        || !SecureIdentity.validFingerprint(offer.sha256)) continue;
                if (format == 1 || !offer.storedOrigin.startsWith("uri:")) offer.file = new File(offer.storedOrigin);
                offer.expires = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
                        Math.min(TimeUnit.DAYS.toMillis(7), remaining));
                node.offers.put(key, offer);
            }
            states = readOfferStates(in);
        }
        for (Map.Entry<String, StoredOfferState> entry : states.entrySet()) {
            Offer offer = node.offers.get(entry.getKey());
            if (offer == null) continue;
            StoredOfferState state = entry.getValue();
            offer.state = state.state;
            offer.percent = state.percent;
            offer.storedMessageState = state.messageState;
            if (Message.SOURCE_CHANGED.equals(state.messageState) || "已取消发送".equals(state.messageState)
                    || "原附件已改变".equals(state.state)) stopped.add(offer.packet);
        }
        Iterator<Offer> iterator = node.offers.values().iterator();
        while (iterator.hasNext()) {
            Offer offer = iterator.next();
            if (!revoked(offer.state) && (offer.stored || "对方已校验保存".equals(offer.state))) {
                offer.stored = true;
                offer.state = "对方已校验保存";
                offer.percent = 100;
            } else if (revoked(offer.state) || stopped.contains(offer.packet)) {
                iterator.remove();
                offer.stored = false;
                offer.canceled = true;
                if (!revoked(offer.state)) offer.state = "已取消发送";
                canceled.put(offer.packet + ":" + offer.id, offer);
            }
        }
        return true;
    }

    static boolean commitIdleFileDeletion(LanNode node, String peer, long packet, int fileId, String state,
            boolean pendingOffer, java.util.function.BooleanSupplier commit) throws IOException {
        // 与认领发送流、同号重试共用写锁，避免复核到删除之间出现新流。
        synchronized (writer) {
            if (node.closed || node.hasActiveOutgoingFile(peer, packet, fileId)) return false;
            if (node.canCancelOutgoingFile(peer, packet, fileId)) {
                if (!node.cancelOutgoingFile(peer, packet, fileId, state, true)) return false;
            } else if (pendingOffer && node.dataRoot != null && !node.offering(peer, packet, fileId)) {
                // 启动时原件暂不可读的邀请只从内存移除，仍须防止恢复授权后从快照重新发布。
                LanNode.cancelStoredOffer(node.dataRoot, peer, packet, fileId);
            }
            return commit.getAsBoolean();
        }
    }

    static void cancel(File root, String peerId, Collection<Long> packets, boolean onlyUndelivered) throws IOException {
        cancel(root, peerId, packets, onlyUndelivered, null);
    }

    static void cancel(File root, String peerId, Collection<Long> packets, boolean onlyUndelivered, Integer fileId)
            throws IOException {
        if(packets.isEmpty())return;
        File saved=new File(root,"transfer-offers.dat");Set<Long> selectedPackets=new HashSet<>(packets);
        synchronized(writer){
            if(!saved.isFile())return;if(saved.length()>64*1024*1024)throw new IOException("文件任务记录过大");
            byte[] bytes=Files.readAllBytes(saved.toPath());List<StoredOfferSpan> spans=new ArrayList<>();int format,count,metadataStart;Map<String,StoredOfferState> states;
            Map<String,Completion> completed=readCompletions(root);
            try(DataInputStream input=new DataInputStream(new ByteArrayInputStream(bytes))){
                format=input.readInt();if(format!=1&&format!=2)throw new IOException("文件任务版本不支持");count=input.readInt();if(count<0||count>MAX_STORED_OFFERS)throw new IOException("文件任务数量无效");
                for(int index=0;index<count;index++){
                    int start=bytes.length-input.available();long packet=input.readLong();int file=input.readInt();input.readUTF();input.readLong();input.readLong();input.readLong();
                    String deviceId=input.readUTF(),fingerprint=input.readUTF(),sha256=input.readUTF();
                    for(int field=0;field<5;field++)input.readUTF();String peer=input.readUTF();
                    spans.add(new StoredOfferSpan(start,bytes.length-input.available()-start,packet,file,peer,sha256,deviceId,fingerprint));
                }
                metadataStart=bytes.length-input.available();states=readOfferStates(input);
            }
            spans.removeIf(span->{
                if (fileId != null && span.file != fileId) return false;
                StoredOfferState state=states.get(span.packet+":"+span.file);
                Completion completion=completed.get(span.packet+":"+span.file);
                boolean stored = completion != null && span.sha256.equals(completion.sha256)
                        && span.deviceId.equals(completion.deviceId) && span.fingerprint.equals(completion.fingerprint);
                if (stored || !span.peer.equals(peerId) || !selectedPackets.contains(span.packet)) return false;
                if (state == null) return true;
                if (!onlyUndelivered) return !"对方已校验保存".equals(state.state) && !revoked(state.state);
                return !isCompletedState(state.state)
                        && !"已送达".equals(state.messageState);
            });
            if(spans.size()==count)return;
            ByteArrayOutputStream buffer=new ByteArrayOutputStream();
            try(DataOutputStream output=new DataOutputStream(buffer)){
                output.writeInt(format);output.writeInt(spans.size());for(StoredOfferSpan span:spans)output.write(bytes,span.start,span.length);
                if(metadataStart<bytes.length){
                    output.writeInt(OFFER_STATES_MARKER);output.writeInt((int)spans.stream().filter(span->states.containsKey(span.packet+":"+span.file)).count());
                    for(StoredOfferSpan span:spans){
                        StoredOfferState state=states.get(span.packet+":"+span.file);if(state==null)continue;
                        output.writeLong(span.packet);output.writeInt((int)span.file);output.writeUTF(state.state);output.writeInt(state.percent);output.writeUTF(state.messageState);
                    }
                }
            }
            SecureIdentity.atomic(saved,buffer.toByteArray());
        }
    }
}
