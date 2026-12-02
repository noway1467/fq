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

    SendPreparationQueue(ChatService service,ArrayDeque<ChatService.QueuedTransfer> queued) {
        this.service=service;
        this.queued=queued;
    }

    boolean enqueue(Runnable start,Runnable cleanup) {
        if(queued.size()>=100) {
            cleanup.run();
            service.showError("排队任务已达100项，请先处理已有任务");
            return false;
        }
        queued.addLast(new ChatService.QueuedTransfer(start,cleanup));
        service.changed();
        return true;
    }

    boolean startNext() {
        ChatService.QueuedTransfer next=queued.pollFirst();
        if(next==null)return false;
        next.start.run();
        return true;
    }

    void cancelQueued() {
        while(!queued.isEmpty())queued.removeFirst().cleanup.run();
    }

    private void preflightCopies(List<Uri> uris,LanNode.Transfer task)throws IOException {
        long total=0;int known=0;
        for(Uri uri:uris){checkTransfer(task);try(Cursor cursor=service.getContentResolver().query(uri,new String[]{OpenableColumns.SIZE},null,null)){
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
    void sendFolder(LanNode.Peer peer,Uri tree){sendBatch(peer,()->SendFiles.folder(service,tree,SendFiles.batchLimit(service)));}
    private interface BatchSource {List<SendFiles.Entry> read()throws IOException;}
    private void sendBatch(LanNode.Peer peer,BatchSource source){
        service.transferJob(task->{
            LanNode current=service.requireNode();
            current.verifyPeer(peer,task);
            List<SendFiles.Entry> entries=source.read();
            current.checkOfferCapacity(entries.size());
            preflightCopies(entries.stream().map(e->e.uri).collect(java.util.stream.Collectors.toList()),task);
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
                        try(InputStream in=service.getContentResolver().openInputStream(entry.uri);
                        OutputStream out=new FileOutputStream(copy)){
                            service.copy(in,out,task,LanNode.availableSpace(dir),"暂存空间不足");
                        }
                        relatives.put(copy.getCanonicalPath(),entry.relative);
                    }
                    current.awaitSendSlot(task);
                    current.sendFiles(peer,copies,relatives);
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
        },()->{},"全部文件邀请已发送，接收状态见各文件","已取消，已发邀请保留",true);
    }
    private boolean sendFiles(LanNode.Peer peer,List<Uri> uris,String keyboardMime,Runnable finished) {
        int limit=SendFiles.batchLimit(service);
        if(uris==null||uris.isEmpty()||uris.size()>limit) { finished.run();service.showError("每批请选择 1–"+limit+" 个文件，可在设置中调整");return false; }
        List<Uri> batch=new ArrayList<>(new LinkedHashSet<>(uris));
        return service.transferJob(task->{
            LanNode current=service.requireNode();
            current.checkOfferCapacity(batch.size());
            List<File> staged=new ArrayList<>();
            int published=0;
            current.verifyPeer(peer,task);
            if(keyboardMime==null){
                List<LanNode.Source> direct=new ArrayList<>();
                boolean stable=true;
                for(Uri uri:batch)try{
                    direct.add(new DocumentSource(service,uri));
                }
                catch(IOException unavailable){
                    stable=false;
                    break;
                }
                if(stable){
                    for(int start=0;start<direct.size();
                    start+=20){
                        checkTransfer(task);
                        current.awaitSendSlot(task);
                        current.sendSources(peer,direct.subList(start,Math.min(start+20,direct.size())));
                    }
                    return;
                }
            }
            service.cleanStaging();
            if(keyboardMime==null)preflightCopies(batch,task);
            try {
                for(Uri uri:batch) {
                    int index=staged.size()+1;
                    service.main.post(()->{if(!service.stopped&&service.transfer==task&&!task.isCancelled()){service.transferStatus="正在准备发送文件 "+index+" / "+batch.size();service.changed();}});
                    if(task.isCancelled()) throw new IOException("已取消发送");
                    if(uri==null||!"content".equals(uri.getScheme())) throw new IOException("请选择系统文件选择器授权的文件");
                    String name="文件"; long declared=-1;
                    try(Cursor c=service.getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE},null,null)) {
                        if(c!=null&&c.moveToFirst()) {
                            int nameColumn=c.getColumnIndex(OpenableColumns.DISPLAY_NAME), sizeColumn=c.getColumnIndex(OpenableColumns.SIZE);
                            if(nameColumn>=0) name=c.getString(nameColumn);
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
                        service.changed();
                    }});
                        // 不信任提供方上报大小：未知/错误大小同样在每次写入前受剩余容量限制。
                        try(InputStream input=service.getContentResolver().openInputStream(uri);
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
                current.awaitSendSlot(task);
                int end=Math.min(offset+20,staged.size());
                current.sendMessage(peer,"",staged.subList(offset,end));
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
        },finished,"","已取消，已发邀请保留；未发文件需重新选择",keyboardMime==null);
    }
}
