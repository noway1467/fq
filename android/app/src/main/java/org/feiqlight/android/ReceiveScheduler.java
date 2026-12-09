package org.feiqlight.android;

import android.content.Context;
import android.net.Uri;
import org.feiqlight.android.ChatService.FileProgress;
import org.feiqlight.android.ChatService.ReceiveRequest;
import org.feiqlight.android.core.*;
import java.io.*;
import java.util.*;

import static org.feiqlight.android.ChatService.fileKey;
import static org.feiqlight.android.ChatService.wasStored;

/** 等待队列由主线程调度，接收句柄仍由服务生命周期与实际工作线程共同收尾。 */
final class ReceiveScheduler {
    private final ChatService service;
    private final LinkedHashMap<String,ReceiveRequest> waiting;
    private final Map<String, PendingRejection> rejections = new HashMap<>();

    private static final class PendingRejection {
        final Set<ReceiveRequest> remaining = new HashSet<>();
        final Runnable done;
        PendingRejection(Runnable done) { this.done = done; }
    }

    ReceiveScheduler(ChatService service,LinkedHashMap<String,ReceiveRequest> waiting) {
        this.service=service;
        this.waiting=waiting;
    }

    void discardReceiveBatch(ReceiveRequest request) {
        LanNode current=service.node;if(current!=null&&request!=null)current.discardFileBatch(request.task);
    }
    void cancelFile(String peer,long packet,long file) {
        FileProgress p=service.progress(peer,packet,file,false);
        if(p!=null&&(wasStored(p.state)||p.state.equals("已拒绝")||p.state.equals("对方已取消发送")))return;
        waiting.values().removeIf(r->r.peer.id().equals(peer)&&r.packet==packet&&r.file.id==file);
        ReceiveRequest active=service.activeReceives.get(fileKey(peer,packet,file,false));
        if(active!=null&&active.peer.id().equals(peer)&&active.packet==packet&&active.file.id==file) {
            active.cancelRequested = true;
            LanNode.Transfer task=active.task;
            if(task!=null)task.close();
            discardReceiveBatch(active);
            return;
        }
        if(p!=null&&p.task!=null&&TransferStage.active(p.state)){p.task.close();return;}
        service.queue(()->{
            try {
                LanNode.Message message=service.store.findMessage(peer,packet,false);
                if(message==null)return;
                Protocol.Attachment attachment=message.files.stream().filter(item->item.id==file).findFirst().orElse(null);
                if(attachment==null)return;
                File target=service.receivedFile(peer,packet,attachment);
                if(service.storage.exists(target)||service.storage.saved(target)!=null)return;
                LanNode.Peer source=service.store.findPeer(peer);
                if(source==null)return;
                LanNode.discardPartial(source,packet,attachment,target);
                service.main.post(()->{if(!service.stopped){service.fileProgress(peer,packet,file,false,0,"已取消 · 点击重试",null);service.changed();}});
            } catch(IOException error){service.fail(error);}
        });
    }
    void pauseFile(String peer,long packet,long file) {
        FileProgress p=service.progress(peer,packet,file,false);
        if(p!=null&&(p.state.equals("已保存")||p.state.equals("已拒绝")||p.state.equals("对方已取消发送")||p.state.equals("本机文件已删除")))return;
        waiting.values().removeIf(r->r.peer.id().equals(peer)&&r.packet==packet&&r.file.id==file);
        ReceiveRequest active=service.activeReceives.get(fileKey(peer,packet,file,false));
        if (active != null && active.cancelRequested) return;
        if(active!=null&&active.peer.id().equals(peer)&&active.packet==packet&&active.file.id==file) {
            LanNode.Transfer task=active.task;
            if(task!=null)task.pause();
            discardReceiveBatch(active);
        } else if(p!=null&&p.task!=null&&TransferStage.active(p.state)) p.task.pause();
        else service.fileProgress(peer,packet,file,false,p==null?0:p.percent,"已暂停",null);
    }
    void pauseAllReceives() {
        for(ReceiveRequest request:new ArrayList<>(waiting.values()))pauseFile(request.peer.id(),request.packet,request.file.id);
        for(ReceiveRequest active:new ArrayList<>(service.activeReceives.values()))pauseFile(active.peer.id(),active.packet,active.file.id);
        service.changed();service.notifyTransfers.run();
    }
    void pauseReceives(List<ChatStore.FileTask> items) {
        Set<String> selected=new HashSet<>();
        for(ChatStore.FileTask item:items)if(item.guestFile==null&&!item.message.outgoing)selected.add(fileKey(item.peer,item.message.number,item.file.id,false));
        // 先移走选中的排队项；暂停活跃接收后，队列只能继续启动列表外的任务。
        for(ReceiveRequest request:new ArrayList<>(waiting.values())) {
            if(selected.contains(fileKey(request.peer.id(),request.packet,request.file.id,false)))pauseFile(request.peer.id(),request.packet,request.file.id);
        }
        for(ReceiveRequest active:new ArrayList<>(service.activeReceives.values()))if(selected.contains(fileKey(active.peer.id(),active.packet,active.file.id,false)))pauseFile(active.peer.id(),active.packet,active.file.id);
        service.changed();service.notifyTransfers.run();
    }

    void enqueue(LanNode.Peer peer,LanNode.Message message) {
        for(Protocol.Attachment file:message.files) {
            if(service.incomingOfferCanceled(peer.id(),message.number,file.id))continue;
            String key=service.receivedFile(peer,message.number,file).getName();
            if(waiting.size()>=SendFiles.limit(service.getSharedPreferences("settings",Context.MODE_PRIVATE),"pending_file_limit",10000)) { service.showError("待接收文件已达设置上限，可调大上限后从传输任务继续"); break; }
            waiting.putIfAbsent(key,new ReceiveRequest(peer,message.number,file));
        }
        drain();
    }
    void drain() {
        if(service.stopped||service.disconnecting||!service.online()||waiting.isEmpty()) return;
        waiting.values().removeIf(r->service.incomingOfferCanceled(r.peer.id(),r.packet,r.file.id));
        if(!service.storage.autoRetry())waiting.values().removeIf(request->{
            if(!request.autoRetry)return false;
            FileProgress progress=service.progress(request.peer.id(),request.packet,request.file.id,false);
            service.fileProgress(request.peer.id(),request.packet,request.file.id,false,progress==null?0:progress.percent,"连接已断开",null);
            return true;
        });
        while(service.activeReceives.size()<service.concurrentReceiveLimit()) {
        ReceiveRequest next=waiting.values().stream().filter(r->{
            if(service.receivedFileOperations.contains(service.receivedFile(r.peer,r.packet,r.file)))return false;
            if(r.autoRetry&&(!r.peer.online||!service.node.isPeerTrusted(r.peer)))return false;
            FileProgress p=service.progress(r.peer.id(),r.packet,r.file.id,false);
            return service.storage.automatic()||p!=null&&p.state.equals("排队中");
        }).findFirst().orElse(null);
        if(next==null)break;
        int before=waiting.size();receive(next.peer,next.packet,next.file,next.autoRetry);
        if(before==waiting.size())break;
        }
    }
    void networkReset() {
        for(ReceiveRequest request:waiting.values()){
            FileProgress progress=service.progress(request.peer.id(),request.packet,request.file.id,false);
            if(progress!=null&&"排队中".equals(progress.state))service.fileProgress(request.peer.id(),request.packet,request.file.id,false,progress.percent,"连接已断开",null);
        }
        waiting.clear();
        for(ReceiveRequest request:service.activeReceives.values())if(request.task!=null&&!request.task.isCancelled()){
            // 系统断连保留断点，但不能伪装为用户暂停，否则自动恢复会永久跳过。
            request.connectionInterrupted=true;
            FileProgress progress=service.progress(request.peer.id(),request.packet,request.file.id,false);
            service.fileProgress(request.peer.id(),request.packet,request.file.id,false,progress==null?0:progress.percent,"连接已断开",null);
            request.task.pause();
        }
    }
    void receive(LanNode.Peer peer,long packet,Protocol.Attachment file,boolean autoRetry) {
        if (rejections.containsKey(peer.id() + ":" + packet)) return;
        if(autoRetry&&(!service.storage.autoRetry()||service.node==null||!peer.online||!service.node.isPeerTrusted(peer)))return;
        if(service.incomingOfferCanceled(peer.id(),packet,file.id))return;
        File target=service.receivedFile(peer,packet,file);
        if(service.receivedFileOperations.contains(target)) {
            ReceiveRequest current=service.activeReceives.get(fileKey(peer.id(),packet,file.id,false));
            if(current==null||!current.peer.id().equals(peer.id())||current.packet!=packet||current.file.id!=file.id)service.showError("此文件正在处理，请完成后再接收");
            return;
        }
        String receiveKey=fileKey(peer.id(),packet,file.id,false);FileProgress before=service.progress(peer.id(),packet,file.id,false);
        if(before!=null&&("已拒绝".equals(before.state)||"对方已取消发送".equals(before.state)||"已导入记录".equals(before.state)))return;
        if(before!=null&&wasStored(before.state))service.rememberReceivedBefore(receiveKey,true);
        if(service.activeReceives.size()>=service.concurrentReceiveLimit()) {
            if(service.activeReceives.containsKey(receiveKey))return;
            if(!waiting.containsKey(target.getName())&&waiting.size()>=SendFiles.limit(service.getSharedPreferences("settings",Context.MODE_PRIVATE),"pending_file_limit",10000)){service.showError("待接收文件已达设置上限，请处理已有任务或在设置中调大");return;}
            // 排队进度也会写库；先读取旧终态，避免覆盖后丢失「曾保存」标记。
            if(before==null)service.queue(()->{ChatStore.TransferState saved=service.store.transfer(receiveKey);if(saved!=null&&wasStored(saved.state))service.rememberReceivedBefore(receiveKey,true);});
            ReceiveRequest queued=new ReceiveRequest(peer,packet,file);queued.autoRetry=autoRetry;
            // 先移走旧条目，避免 putAll 把用户刚接管的手动来源覆盖回自动重试。
            waiting.remove(target.getName());
            LinkedHashMap<String,ReceiveRequest> reordered=new LinkedHashMap<>();reordered.put(target.getName(),queued);reordered.putAll(waiting);waiting.clear();waiting.putAll(reordered);
            FileProgress previous=service.progress(peer.id(),packet,file.id,false);service.fileProgress(peer.id(),packet,file.id,false,previous==null?0:previous.percent,"排队中",null);return;
        }
        if(!service.receivedFileOperations.add(target)){service.showError("此文件正在处理，请完成后再接收");return;}
        waiting.remove(target.getName());
        ReceiveRequest request=new ReceiveRequest(peer,packet,file);long epoch=service.receiveEpoch();
        service.receiveJob(request,task->{
            if(service.incomingOfferCanceled(peer.id(),packet,file.id))request.offerCanceled=true;
            if(autoRetry)task.requireTrustedPeer();
            if(request.offerCanceled||request.rejected)task.close();
            java.util.function.BiConsumer<Integer,String> progress=(percent,state)->service.main.post(()->{
                if(service.receiveCurrent(epoch)&&!request.offerCanceled&&!request.rejected&&(!request.connectionInterrupted||"连接已断开".equals(state)||"已保存".equals(state)))service.fileProgress(peer.id(),packet,file.id,false,percent,state,TransferStage.active(state)?task:null);
            });
            int[] last = {before == null ? 0 : before.percent};
            try {
            LanNode.Message storedMessage=service.io.submit(()->service.store.findMessage(peer.id(),packet,false)).get();
            if(storedMessage==null||"已导入记录".equals(storedMessage.state)||storedMessage.files.stream().noneMatch(item->item.id==file.id))return;
            if(before==null) {
                ChatStore.TransferState saved=service.io.submit(()->service.store.transfer(receiveKey)).get();
                if(saved!=null&&("已拒绝".equals(saved.state)||"对方已取消发送".equals(saved.state)||"已导入记录".equals(saved.state)))return;
                if(saved!=null&&wasStored(saved.state))service.rememberReceivedBefore(receiveKey,true);
                if (saved != null) last[0] = saved.percent;
            }
            progress.accept(last[0], "连接中 · 点击取消");
            File dir=service.directory("received");
            if(!service.storage.exists(target)) {
                if(service.storage.saved(target)!=null)throw new IOException(ReceivedStorage.UNAVAILABLE);
                long partial=LanNode.partialLength(peer,packet,file,target);
                LanNode.requireSpace(dir,file.size-(partial<=file.size?partial:0));
                service.requireNode().receiveFile(peer,packet,file,target,task,new LanNode.Progress() {
                    private boolean verifying;
                    @Override public void update(int percent) { update(percent,0); }
                    @Override public void update(int percent,double bytesPerSecond) {
                        last[0]=percent;
                        if(verifying)return;
                        service.main.post(()->{
                            if(service.receiveCurrent(epoch)&&!request.offerCanceled
                                &&!request.rejected&&!request.connectionInterrupted)service.fileProgress(peer.id(),packet,file.id,false,percent,"接收中 · 点击取消",bytesPerSecond,task);
                        });
                    }
                    @Override public void stage(String value) { verifying=true;last[0]=100;progress.accept(100,value); }
                });
            }
            progress.accept(100,"保存中 · 点击取消");
            Uri exported=target.isFile()?service.storage.save(target,file.name,file.relativePath,task):service.storage.saved(target);
            Uri openUri=exported!=null?exported:ReceivedFileProvider.uri(service,target,file.name);
            service.main.post(()->{
                if(!service.receiveCurrent(epoch)||request.offerCanceled||request.rejected)return;
                service.fileProgress(peer.id(),packet,file.id,false,100,"已保存",null);
                FileProgress saved=service.fileProgress.get(receiveKey);if(saved!=null)saved.openUri=openUri;
            });service.rememberReceivedBefore(receiveKey,false);
            } catch(LanNode.OfferRevokedException e) {
                if(request.rejected)return;
                request.offerCanceled=true;offerCanceled(peer,packet,file.id);
            } catch(Exception e) {
                if(request.offerCanceled||request.rejected)return;
                String failure="接收失败 · 点击续传："+e.getMessage();
                if(e instanceof SecureIdentity.TrustException)failure="设备身份核对未通过";
                else if(e instanceof SecurityException||ReceivedStorage.UNAVAILABLE.equals(e.getMessage()))failure=ReceivedStorage.UNAVAILABLE;
                // 主动取消的终态由清理回调发布，不能在断点仍被占用时先显示可重试。
                if (!request.cancelRequested) {
                    int percent = target.isFile() ? 100
                            : task.isPaused() ? last[0] : task.isCancelled() ? 0 : last[0];
                    String state = target.isFile() ? "已保存" : request.connectionInterrupted ? "连接已断开"
                            : task.isPaused() ? "已暂停" : task.isCancelled() ? "已取消 · 点击重试" : failure;
                    progress.accept(percent, state);
                }
                // 保存目录失败时内部完整文件已经是正式文件；网络中断仍只由附件卡片反馈。
                if(!target.isFile()&&e instanceof IOException){service.diagnostics.record(Diagnostics.Event.TaskFailed);return;}
                if(autoRetry){service.diagnostics.record(Diagnostics.Event.TaskFailed);return;}
                throw e;
            }
        }, () -> finishReceive(request, target));
        // 已有关联消息的任务不再占据输入框上方；复制等无消息任务仍保留公共提示。
        if (!service.busy.get() && peer.id().equals(service.activePeer)) service.transfers.dismissOutcome();
        service.changed();
    }
    void finishReceive(ReceiveRequest request, File target) {
        LanNode.Peer peer = request.peer;
        long packet = request.packet;
        Protocol.Attachment file = request.file;
        String receiveKey = fileKey(peer.id(), packet, file.id, false);
        String batchKey = peer.id() + ":" + packet;
        PendingRejection batch = rejections.get(batchKey);
        boolean finishBatch = batch != null && batch.remaining.remove(request) && batch.remaining.isEmpty();
        // 文件清理与最终状态回写结束后才放行重新接收，避免旧收尾覆盖新任务。
        Runnable release = () -> {
            service.receivedFileOperations.remove(target);
            if (!service.stopped) drain();
        };
        if (!request.offerCanceled && !request.rejected && !request.cancelRequested) {
            service.main.post(release);
            return;
        }
        service.queue(()->{
            Runnable outcome = () -> { };
            try {
                boolean saved=service.storage.exists(target),wasBefore=service.receivedBefore.contains(receiveKey);
                if(!saved)LanNode.discardPartial(peer,packet,file,target);
                if (request.rejected) {
                    if (!request.rejectWholeOffer) rejectIncomingOffer(peer, packet, file.id);
                    else if (finishBatch) rejectIncomingOffer(peer, packet, null);
                }
                else if (request.offerCanceled) finishIncomingOffer(peer,packet,"对方已取消发送",null,file.id);
                if (!request.rejectWholeOffer || finishBatch || saved)
                    service.rememberReceivedBefore(receiveKey, false);
                if(saved) {
                    // 拒绝或取消晚于落盘：文件已保留，被标记拦下的「已保存」终态在此补发，卡片不能停在「保存中」。
                    outcome = () -> {
                        if (!service.stopped) service.fileProgress(peer.id(), packet, file.id, false, 100, "已保存", null);
                    };
                } else if(!request.rejected) {
                    String ended = wasBefore ? "本机文件已删除"
                            : request.offerCanceled ? "对方已取消发送" : "已取消 · 点击重试";
                    outcome = () -> {
                        FileProgress latest = service.progress(peer.id(), packet, file.id, false);
                        if (!service.stopped && (latest == null || !"已保存".equals(latest.state)))
                            service.fileProgress(peer.id(), packet, file.id, false, 0, ended, null);
                    };
                }
                if (finishBatch && batch.done != null) batch.done.run();
                else if (!request.rejectWholeOffer && request.afterReject != null) request.afterReject.run();
            } catch (IOException e) { service.fail(e); }
            finally {
                Runnable completed = outcome;
                service.main.post(() -> {
                    if (finishBatch) rejections.remove(batchKey, batch);
                    release.run();
                    completed.run();
                });
            }
        });
    }

    void reject(LanNode.Peer peer,long packet) {
        reject(peer,packet,null);
    }
    void reject(LanNode.Peer peer,long packet,Integer fileId) {
        reject(peer,packet,fileId,null);
    }
    void reject(LanNode.Peer peer,long packet,Integer fileId,Runnable done) {
        String batchKey = peer.id() + ":" + packet;
        if (rejections.containsKey(batchKey)) return;
        PendingRejection batch = fileId == null ? new PendingRejection(done) : null;
        if (batch != null) {
            for (ReceiveRequest request : service.activeReceives.values()) {
                if (request.peer.id().equals(peer.id()) && request.packet == packet) batch.remaining.add(request);
            }
            if (!batch.remaining.isEmpty()) rejections.put(batchKey, batch);
        }
        waiting.values().removeIf(r->r.peer.id().equals(peer.id())&&r.packet==packet&&(fileId==null||r.file.id==fileId));
        boolean active=false;
        for(ReceiveRequest request:service.activeReceives.values())if(request.peer.id().equals(peer.id())&&request.packet==packet&&(fileId==null||request.file.id==fileId)) {
            // 接收线程退出并释放句柄后，再在完成回调中清理断点和拒收，避免删除仍在写入的文件。
            active = true;
            request.rejectWholeOffer |= fileId == null;
            request.rejected = true;
            if (fileId != null && done != null) request.afterReject = done;
            LanNode.Transfer task=request.task;if(task!=null)task.close();discardReceiveBatch(request);
        }
        if(active)return;
        service.queue(()->{rejectIncomingOffer(peer,packet,fileId);if(done!=null)done.run();});
    }
    private void rejectIncomingOffer(LanNode.Peer peer,long packet,Integer fileId) {
        finishIncomingOffer(peer,packet,"已拒绝",null,fileId);
        LanNode current=service.node;
        if(current==null||service.stopped||service.disconnecting) {service.showError("已本地拒收并清理未完成文件；连接后请重新同步拒收通知");return;}
        try {current.reject(peer,packet,fileId);}
        catch(IOException e) {service.showError("已本地拒收；通知无法排队："+e.getMessage());}
        if(!current.networkAvailable())service.showError("已本地拒收，待网络恢复后自动同步给对方");
    }
    void offerCanceled(LanNode.Peer peer, long packet) { offerCanceled(peer, packet, null); }
    void offerCanceled(LanNode.Peer peer, long packet, Integer fileId) {
        offerCanceled(peer, packet, fileId, service.receiveEpoch());
    }

    void offerCanceled(LanNode.Peer peer, long packet, Integer fileId, long epoch) {
        if (!service.currentConnection(epoch)) throw new IllegalStateException("取消通知所属连接已结束");
        String key = peer.id() + ":" + packet + (fileId == null ? "" : ":" + fileId);
        synchronized (service.canceledIncomingOffers) {
            service.canceledIncomingOffers.put(key, true);
            if (service.canceledIncomingOffers.size() > 2048)
                service.canceledIncomingOffers.remove(service.canceledIncomingOffers.keySet().iterator().next());
        }
        for (ReceiveRequest active : service.activeReceives.values()) {
            if (!active.peer.id().equals(peer.id()) || active.packet != packet || fileId != null && active.file.id != fileId) continue;
            active.offerCanceled = true;
            if (active.task != null) active.task.close();
            discardReceiveBatch(active);
        }
        service.main.post(() -> {
            if (!service.currentConnection(epoch)) return;
            waiting.values().removeIf(r -> r.peer.id().equals(peer.id()) && r.packet == packet && (fileId == null || r.file.id == fileId));
            service.changed();
        });
        service.transfers.commitIncoming(epoch, () -> {
            service.store.incomingCancellation(key);
            finishIncomingOffer(peer, packet, "对方已取消发送", null, fileId);
            return null;
        }, null);
    }
    void finishIncomingOffer(LanNode.Peer peer,long packet,String state,ReceiveRequest exiting) {
        finishIncomingOffer(peer,packet,state,exiting,null);
    }
    void finishIncomingOffer(LanNode.Peer peer,long packet,String state,ReceiveRequest exiting,Integer fileId) {
        LanNode.Message message=service.store.findMessage(peer.id(),packet,false);
        if(message==null)return;
        List<Protocol.Attachment> unfinished=new ArrayList<>();int kept=0;boolean restored=false;
        for(Protocol.Attachment file:message.files) {
            if(fileId!=null&&file.id!=fileId){kept++;continue;}
            File target=service.receivedFile(peer,packet,file);String key=fileKey(peer.id(),packet,file.id,false);
            ChatStore.TransferState previous = service.store.transfer(key);
            boolean stored = previous != null && wasStored(previous.state);
            // 先到的拒收或撤销已经是终态。对端迟到的另一种通知不能把数据库和界面改成两种结果。
            if (previous != null && !state.equals(previous.state)
                    && ("已拒绝".equals(previous.state) || "对方已取消发送".equals(previous.state))) {
                kept++;
                continue;
            }
            if(service.storage.exists(target)){service.rememberReceivedBefore(key,false);kept++;continue;}
            if(service.receivedBefore.contains(key)) {
                // 重新接收途中邀请失效或被拒绝：附件此前保存过，只恢复「本机文件已删除」，不从消息里移除。
                kept++;
                if(!stored)restored=true;
                if(!service.activeReceives.containsKey(key)&&(exiting==null||exiting.file.id!=file.id)) {
                    try {LanNode.discardPartial(peer,packet,file,target);}
                    catch(IOException e){service.showError(state+"；断点清理未完成："+e.getMessage());}
                    service.rememberReceivedBefore(key,false);
                }
                service.store.transfer(key,peer.id(),packet,0,"本机文件已删除");
                service.main.post(()->{if(!service.stopped)service.fileProgress(peer.id(),packet,file.id,false,0,"本机文件已删除",null);});
                continue;
            }
            // 已接收后删除的是本机文件；取消剩余邀请不能再把这条附件历史当成未完成项移除。
            if(wasStored(message.state)||stored){kept++;continue;}
            unfinished.add(file);
            // 活跃线程的 finally 负责释放句柄；完成回调还会用原附件元数据补清一次。
            if(!service.activeReceives.containsKey(key)&&(exiting==null||exiting.file.id!=file.id))
                try {LanNode.discardPartial(peer,packet,file,target);}
                catch(IOException e){service.showError(state+"；断点清理未完成："+e.getMessage());}
            service.store.transfer(fileKey(peer.id(),packet,file.id,false),peer.id(),packet,0,state);
            service.main.post(()->{if(!service.stopped)service.fileProgress(peer.id(),packet,file.id,false,0,state,null);});
        }
        if(restored&&unfinished.isEmpty()&&!state.equals("已拒绝"))service.showError("原邀请已失效，请让对方重新发送");
        // 整批附件都已保存或保存过时，拒绝不改写消息状态与正文。
        if(!unfinished.isEmpty()||state.equals("已拒绝")&&kept==0) {
            if(fileId!=null){service.publish();return;}
            message.files.removeAll(unfinished);
            String marker=state.equals("已拒绝")?"[附件已拒绝]":"[对方已取消发送]";
            if(!message.text.endsWith(marker))message.text+=(message.text.isEmpty()?"":"\n")+marker;
            message.state=state;service.store.message(peer,message,true,true);
        }
        service.publish();
    }
}
