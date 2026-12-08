package org.feiqlight.android;

import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import org.feiqlight.android.core.*;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.function.Consumer;

import static org.feiqlight.android.ChatService.checkTransfer;

/** 未提交的发送任务仅在服务存活期间排队，清除时须归还各批次持有的授权。 */
final class SendPreparationQueue {
    private final ChatService service;
    private final ArrayDeque<ChatService.QueuedTransfer> queued;
    static final class Preparation {
        final String id=UUID.randomUUID().toString(),peer,title;
        final LanNode node;
        final LanNode.Peer target;
        final int items;
        volatile int epoch, submitted;
        final boolean trusted;
        final LanNode.Message reply;
        volatile LanNode.Transfer task;
        volatile boolean canceled, verifying, waiting;
        boolean recoverable = true, lastOnline;
        int attempts, attemptEpoch;
        long nextAttempt;
        String state="本地准备中 · 尚未发送";
        Preparation(ChatService service, LanNode.Peer peer, String title, int items) {
            this.peer = peer.id();
            target = new LanNode.Peer(peer.endpoint, peer.login, peer.host, peer.name, peer.group);
            target.conversationId = peer.id();
            target.deviceId = peer.deviceId;
            target.fingerprint = peer.fingerprint;
            this.title = title;
            this.items = items;
            node = service.node;
            epoch = node == null ? 0 : node.transportEpoch();
            attemptEpoch = epoch;
            trusted = node != null && node.isPeerTrusted(target);
            reply = service.replyTarget(this.peer);
        }
    }
    final List<Preparation> preparing=new java.util.concurrent.CopyOnWriteArrayList<>();
    final SendPreparationRecovery recovery;
    List<Preparation> forPeer(String peer){List<Preparation> result=new ArrayList<>();for(Preparation item:preparing)if(item.peer.equals(peer)&&!item.canceled)result.add(item);return result;}
    private Preparation begin(LanNode.Peer target,String title,int count){
        if(preparing.stream().filter(item->item.peer.equals(target.id())).count()>=100){service.showError("此会话准备中的批次已达 100 批，请稍后再发送");return null;}
        if(preparing.stream().mapToLong(item->item.items).sum()+count>SendFiles.limit(service.getSharedPreferences("settings",0),"pending_file_limit",10000)){service.showError("本地准备队列已达待处理文件上限");return null;}
        Preparation item=new Preparation(service,target,title,count);preparing.add(item);service.preparationAdded(target.id());return item;
    }
    void validate(Preparation item)throws IOException {
        if (item.canceled) throw new IOException("已取消发送");
        if (service.node != item.node || item.node == null) throw new IOException("连接已断开，请重新发送文件");
        if (item.trusted && !item.node.isPeerTrusted(item.target)) {
            throw new SecureIdentity.TrustException("设备信任已撤销，未提交发送");
        }
        if (item.waiting && !service.storage.autoRetry()) throw new IOException("自动重试已关闭，未发送的文件请重新发送");
        if (item.node.transportEpoch() != item.epoch) throw new IOException("网络已切换，未提交的文件请重新发送");
    }
    private void finish(Preparation item){service.queue(()->service.main.post(()->{preparing.remove(item);service.changed();}));}
    void cancel(String id){
        Preparation item=preparing.stream().filter(value->value.id.equals(id)).findFirst().orElse(null);if(item==null||item.canceled)return;
        item.canceled=true;if(item.task!=null)item.task.close();
        for(ChatService.QueuedTransfer entry:new ArrayList<>(queued))if(entry.preparation==item){queued.remove(entry);entry.cleanup.run();}
        service.changed();
        // 等当前批量取消操作全部完成，再启动剩余批次。
        service.main.post(this::startNext);
    }
    void cancelPeer(String peer){for(Preparation item:preparing)if(item.peer.equals(peer))cancel(item.id);}
    void cancelActive(){for(Preparation item:preparing)if(item.task!=null)cancel(item.id);}
    private void state(LanNode.Transfer task,String value){for(Preparation item:preparing)if(item.task==task&&!item.canceled)item.state=value;}
    private void stage(LanNode.Transfer task,String value){service.main.post(()->{if(!service.stopped&&service.transfer==task&&!task.isCancelled()){state(task,value);service.transferStatus=value;service.changed();}});}

    SendPreparationQueue(ChatService service,ArrayDeque<ChatService.QueuedTransfer> queued) {
        this.service=service;
        this.queued=queued;
        recovery = new SendPreparationRecovery(service, this);
    }

    boolean enqueue(Runnable start,Runnable cleanup) {
        return enqueue(start,cleanup,null);
    }
    boolean enqueue(Runnable start,Runnable cleanup,Preparation preparation) {
        if(preparation==null&&queued.size()>=100) {
            cleanup.run();
            service.showError("排队任务已达100项，请先处理已有任务");
            return false;
        }
        queued.addLast(new ChatService.QueuedTransfer(start,cleanup,preparation));
        service.changed();
        return true;
    }

    boolean startNext() {
        if (service.stopped || service.disconnecting || service.busy.get()) return false;
        Set<String> blocked = new HashSet<>();
        for (int remaining = queued.size(); remaining > 0; remaining--) {
            ChatService.QueuedTransfer next = queued.removeFirst();
            Preparation item = next.preparation;
            if (item != null && (blocked.contains(item.peer) || !recovery.ready(item))) {
                blocked.add(item.peer);
                queued.addLast(next);
                continue;
            }
            next.start.run();
            return true;
        }
        recovery.schedule();
        return false;
    }

    void cancelQueued() {
        recovery.close();
        while(!queued.isEmpty())queued.removeFirst().cleanup.run();
    }

    void networkReset() {
        for (Preparation item : preparing) {
            if (item.node == null || item.node != service.node || item.epoch == item.node.transportEpoch()) continue;
            if (recovery.allowed(item)) {
                item.waiting = true;
                item.state = "等待上线自动发送";
            } else cancel(item.id);
        }
        for (ChatService.QueuedTransfer entry : new ArrayList<>(queued)) {
            if (entry.preparation == null) {
                queued.remove(entry);
                entry.cleanup.run();
            }
        }
        recovery.schedule();
        service.changed();
    }

    private void preflightCopies(List<Uri> uris,LanNode.Transfer task)throws IOException {
        long total=0;int known=0;
        for(Uri uri:uris){checkTransfer(task);try(SendContentAccess content=new SendContentAccess(service,task);
                Cursor cursor=content.query(uri,new String[]{OpenableColumns.SIZE})){
            if(cursor!=null&&cursor.moveToFirst()){
                int column=cursor.getColumnIndex(OpenableColumns.SIZE);
                if(column>=0&&!cursor.isNull(column)){
                    long size=cursor.getLong(column);
                    if(size>=0){
                        if(size>Long.MAX_VALUE-total)throw new IOException("所选文件总大小超出支持范围");
                        total+=size;
                        known++;
                    }
                }
            }
        }}
        File offers=service.directory("offers");
        LanNode.requireSpace(offers,total);
        String note="准备 "+uris.size()+" 个文件 · "+String.format(Locale.ROOT,"%.1f MiB",total/1048576.0)+(known<uris.size()?" 起":"")+" · 可用 "+String.format(Locale.ROOT,
            "%.1f GiB",LanNode.availableSpace(offers)/1073741824.0);
        service.main.post(()->{if(!service.stopped&&service.transfer==task){service.transferStatus=note;service.changed();}});
    }
    void sendFile(LanNode.Peer peer,Uri uri) {
        sendFile(peer,uri,null,()->{});
    }
    boolean sendKeyboardImage(LanNode.Peer peer,Uri uri,String mime,Runnable release) {
        if(!service.online()||service.disconnecting) { release.run(); service.showError("请先连接局域网"); return false; }
        // 输入法的临时读取授权不进入长期队列，避免候选面板关闭后才使用失效 URI。
        if(service.busy()){release.run();service.showError("请等待当前文件任务完成后再发送输入法图片");return false;}
        return sendFile(peer,uri,mime,release);
    }
    private boolean sendFile(LanNode.Peer peer,Uri uri,String keyboardMime,Runnable finished) {
        return sendFiles(peer,Collections.singletonList(uri),keyboardMime,finished);
    }
    void sendFiles(LanNode.Peer peer,List<Uri> uris) { sendFiles(peer,uris,null,()->{}); }
    void sendFolder(LanNode.Peer peer, Uri tree) {
        try {
            DocumentGrants.get(service).retain(Collections.singleton(tree));
            sendBatch(peer, tree, task -> SendFiles.folder(service, tree, SendFiles.batchLimit(service), task));
        } catch (IOException error) {
            service.showError(error.getMessage());
        }
    }
    private interface BatchSource {List<SendFiles.Entry> read(LanNode.Transfer task)throws IOException;}
    private void sendBatch(LanNode.Peer peer,Uri tree,BatchSource source){
        Preparation preparation=begin(peer,"发送文件夹",1);if(preparation==null)return;
        LanNode.Peer target = preparation.target;
        service.transferJob(task->{
            LanNode current=service.requireNode();
            stage(task,"等待设备身份验证");
            preparation.verifying = true;
            current.verifyPeer(target,task);
            preparation.verifying = false;
            if(task.preparation!=null){task.preparation.stage("正在展开文件夹");task.preparation.update(0);}
            List<SendFiles.Entry> entries=source.read(task);checkTransfer(task);validate(preparation);
            current.checkOfferCapacity(entries.size());
            List<LanNode.Source> direct=new ArrayList<>();
            for (SendFiles.Entry entry : entries) {
                checkTransfer(task);
                try { direct.add(new DocumentSource(service, entry.uri, tree, entry.relative, task)); }
                catch (IOException unavailable) {
                    checkTransfer(task);
                    direct.clear();
                    break;
                }
            }
            if(direct.size()==entries.size()) {
                for (int start = 0; start < direct.size(); start += 20) {
                    checkTransfer(task);
                    validate(preparation);
                    current.awaitSendSlot(task);
                    int end = Math.min(start + 20, direct.size());
                    current.sendSources(target, direct.subList(start, end), task, start == 0 ? preparation.reply : null);
                    preparation.submitted = end;
                    service.main.post(() -> service.clearReply(target.id(), preparation.reply));
                }
                return;
            }
            long total=0;for(SendFiles.Entry entry:entries)if(entry.size>0){if(entry.size>Long.MAX_VALUE-total)throw new IOException("所选文件总大小超出支持范围");total+=entry.size;}
            LanNode.requireSpace(service.directory("offers"),total);
            int sent=0;
            for(int start=0;start<entries.size();start+=20){List<File> copies=new ArrayList<>();Map<String,String> relatives=new HashMap<>();boolean published=false;
                try {
                    for(SendFiles.Entry entry:entries.subList(start,Math.min(start+20,entries.size()))){
                        checkTransfer(task);
                        String name=entry.relative.substring(entry.relative.lastIndexOf('/')+1);
                        File dir=new File(service.directory("offers"),UUID.randomUUID().toString());
                        if(!dir.mkdir())throw new IOException("无法暂存文件");
                        File copy=new File(dir,name);
                        copies.add(copy);
                        try(SendContentAccess content=new SendContentAccess(service,task);
                        InputStream in=content.open(entry.uri);
                        OutputStream out=new FileOutputStream(copy)){
                            service.copy(in,out,task,LanNode.availableSpace(dir),"暂存空间不足");
                        }
                        relatives.put(copy.getCanonicalPath(),entry.relative);
                    }
                    stage(task,"等待批量确认空位");current.awaitSendSlot(task);
                    validate(preparation);
                    current.sendFiles(target,copies,relatives,task,sent==0?preparation.reply:null);
                    preparation.submitted += copies.size();
                    service.main.post(()->service.clearReply(target.id(),preparation.reply));
                    published=true;
                    sent+=copies.size();
                    final int done=sent;
                    service.main.post(()->{
                        if(service.transfer==task){
                            service.transferStatus="邀请已发送 "+done+" / "+entries.size();
                            service.changed();
                        }
                    });
                }finally{if(!published)for(File copy:copies){Files.deleteIfExists(copy.toPath());Files.deleteIfExists(copy.getParentFile().toPath());}}
            }
        },()->finish(preparation),"全部文件邀请已发送，接收状态见各文件","已取消，已发邀请保留",true,preparation);
    }
    private boolean sendFiles(LanNode.Peer peer,List<Uri> uris,String keyboardMime,Runnable finished) {
        int limit=SendFiles.batchLimit(service);
        if(uris==null||uris.isEmpty()||uris.size()>limit) { finished.run();service.showError("每批请选择 1–"+limit+" 个文件，可在设置中调整");return false; }
        List<Uri> batch=new ArrayList<>(new LinkedHashSet<>(uris));
        try {
            DocumentGrants.get(service).retain(batch);
        } catch (IOException error) {
            finished.run();
            service.showError(error.getMessage());
            return false;
        }
        Preparation preparation=begin(peer,"准备发送 "+batch.size()+" 个文件",batch.size());if(preparation==null){finished.run();return false;}
        preparation.recoverable = keyboardMime == null;
        LanNode.Peer target = preparation.target;
        return service.transferJob(task->{
            LanNode current=service.requireNode();
            current.checkOfferCapacity(batch.size());
            List<File> staged=new ArrayList<>();
            int published=0;
            stage(task,"等待设备身份验证");
            preparation.verifying = true;
            current.verifyPeer(target,task);
            preparation.verifying = false;
            if(keyboardMime==null){
                List<LanNode.Source> direct=new ArrayList<>();
                boolean stable=true;
                for (Uri uri : batch) {
                    checkTransfer(task);
                    try { direct.add(new DocumentSource(service, uri, task)); }
                    catch (IOException unavailable) {
                        checkTransfer(task);
                        stable = false;
                        break;
                    }
                }
                if(stable){
                    for(int start=0;start<direct.size();
                    start+=20){
                        checkTransfer(task);
                        stage(task,"等待批量确认空位");current.awaitSendSlot(task);
                        validate(preparation);
                        int end = Math.min(start + 20, direct.size());
                        current.sendSources(target,direct.subList(start,end),task,start==0?preparation.reply:null);
                        preparation.submitted = end;
                        service.main.post(()->service.clearReply(target.id(),preparation.reply));
                    }
                    return;
                }
            }
            service.cleanStaging();
            if(keyboardMime==null)preflightCopies(batch,task);
            try {
                for(Uri uri:batch) {
                    int index=staged.size()+1;
                    service.main.post(()->{if(!service.stopped&&service.transfer==task&&!task.isCancelled()){service.transferStatus="正在准备发送文件 "+index+" / "+batch.size();state(task,service.transferStatus);service.changed();}});
                    if(task.isCancelled()) throw new IOException("已取消发送");
                    if(uri==null||!"content".equals(uri.getScheme())) throw new IOException("请选择系统文件选择器授权的文件");
                    String name="文件"; long declared=-1;
                    try(SendContentAccess content=new SendContentAccess(service,task);
                            Cursor c=content.query(uri,new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE})) {
                        if(c!=null&&c.moveToFirst()) {
                            int nameColumn=c.getColumnIndex(OpenableColumns.DISPLAY_NAME), sizeColumn=c.getColumnIndex(OpenableColumns.SIZE);
                            if (nameColumn >= 0 && !c.isNull(nameColumn)) {
                                String suppliedName = c.getString(nameColumn);
                                if (!suppliedName.isEmpty()) name = suppliedName;
                            }
                            if(sizeColumn>=0 && !c.isNull(sizeColumn)) declared=c.getLong(sizeColumn);
                        }
                    } catch(IllegalArgumentException | UnsupportedOperationException e) {
                        // 输入法 URI 不一定实现文件选择器的元数据查询；复制仍必须取得真实读取授权。
                        if(keyboardMime==null) throw e;
                        name="键盘表情"; declared=-1;
                    }
                    if(keyboardMime!=null) {
                        String extension;
                        switch(keyboardMime) {
                            case "image/png": extension=".png";
                            break;
                            case "image/jpeg": extension=".jpg";
                            break;
                            case "image/gif": extension=".gif";
                            break;
                            case "image/webp": extension=".webp";
                            break;
                            default: throw new IOException("输入法图片格式不支持");
                        }
                        // 输入法可能只给 UUID 或临时名称；为副本补真实 MIME 对应后缀，不改变原始字节。
                        if(!Protocol.safeName(name)) name="键盘表情";
                        String lower=name.toLowerCase(Locale.ROOT);
                        if(!lower.endsWith(extension)&&!(keyboardMime.equals("image/jpeg")&&lower.endsWith(".jpeg"))) name+=extension;
                        if(!Protocol.safeName(name)) name="键盘表情"+extension;
                    }
                    if(!Protocol.safeName(name)) throw new IOException("文件名称不安全或过长，请先重命名");
                    File offers=service.directory("offers"); long available=LanNode.availableSpace(offers);
                    if(declared>available) throw new IOException("暂存空间不足，请清理发送缓存或释放设备空间");
                    File folder=new File(offers,UUID.randomUUID().toString()); if(!folder.mkdir()) throw new IOException("无法暂存文件");
                    File file=new File(folder,name); staged.add(file);
                    final String displayName=name;final long declaredSize=declared;
                    Consumer<Long> copying=bytes->service.main.post(()->{if(!service.stopped&&service.transfer==task&&!task.isCancelled()){
                        service.transferStatus="本地准备 "+index+" / "+batch.size()+" · "+displayName+" · "+String.format(Locale.ROOT,"%.1f MiB",
                            bytes/1048576.0)+(declaredSize>0?" / "+String.format(Locale.ROOT,"%.1f MiB",declaredSize/1048576.0):"")+"（尚未发送）";
                        state(task,service.transferStatus);
                        service.changed();
                    }});
                        // 不信任提供方上报大小：未知/错误大小同样在每次写入前受剩余容量限制。
                        try(SendContentAccess content=new SendContentAccess(service,task);
                        InputStream input=content.open(uri);
                        OutputStream output=new BufferedOutputStream(new FileOutputStream(file),65536)) {
                            service.copy(input,output,task,available,"暂存空间不足，请清理发送缓存或释放设备空间",copying);
                        }
                        if(task.isCancelled()) throw new IOException("已取消发送");
                }
            // 暂存完成后分组发送；已经发布的邀请保留，失败后可从对应记录处理。
            if(task.isCancelled()) throw new IOException("已取消发送");
            for(int offset=0;offset<staged.size();
            offset+=20){
                checkTransfer(task);
                stage(task,"等待批量确认空位");current.awaitSendSlot(task);
                int end=Math.min(offset+20,staged.size());
                validate(preparation);
                current.sendFiles(target,staged.subList(offset,end),Collections.emptyMap(),task,offset==0?preparation.reply:null);
                preparation.submitted = end;
                service.main.post(()->service.clearReply(target.id(),preparation.reply));
                published=end;
            }
            } finally {
                if(published<staged.size()) {
                    IOException cleanupFailure=null;
                    for(File file:staged.subList(published,staged.size())) try {Files.deleteIfExists(file.toPath());Files.deleteIfExists(file.getParentFile().toPath());}
                    catch(IOException e) {if(cleanupFailure==null)cleanupFailure=new IOException("发送失败，部分暂存副本未清除，可在设置中清理发送缓存");cleanupFailure.addSuppressed(e);}
                    if(cleanupFailure!=null)throw cleanupFailure;
                }
            }
        },()->{finish(preparation);finished.run();},"","已取消，已发邀请保留；未发文件需重新选择",keyboardMime==null,preparation);
    }
}
