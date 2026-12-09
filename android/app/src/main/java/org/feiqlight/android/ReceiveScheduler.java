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
    enum Admission { AUTOMATIC, CHECKING, READY }
    private final ChatService service;
    private final LinkedHashMap<String,ReceiveRequest> waiting;
    private final Map<String, PendingRejection> rejections = new HashMap<>();

    private static final class PendingRejection {
        final Set<ReceiveRequest> remaining = new HashSet<>();
        final Map<Integer, Runnable> deletions = new LinkedHashMap<>();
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
    void cancelFile(String peer, long packet, long file) {
        FileProgress p = service.progress(peer, packet, file, false);
        boolean queued = waiting.values().removeIf(r -> r.peer.id().equals(peer) && r.packet == packet && r.file.id == file);
        ReceiveRequest active = service.activeReceives.get(fileKey(peer, packet, file, false));
        if (active != null && active.peer.id().equals(peer) && active.packet == packet && active.file.id == file) {
            active.cancelRequested = true;
            LanNode.Transfer task = active.task;
            if (task != null) task.close();
            discardReceiveBatch(active);
            return;
        }
        if (!queued && p != null && (IncomingOfferCompletion.ended(p.state) || "已导入记录".equals(p.state))) return;
        if (p != null && p.task != null && TransferStage.active(p.state)) {
            p.task.close();
            return;
        }
        service.queue(() -> {
            try {
                LanNode.Message message = service.store.findMessage(peer, packet, false);
                if (message == null) return;
                Protocol.Attachment attachment = message.files.stream()
                        .filter(item -> item.id == file).findFirst().orElse(null);
                if (attachment == null) return;
                ChatStore.TransferState auth = service.store.authoritativeTransfer(
                        peer, packet, (int) file, false, message.state);
                if (auth != null && IncomingOfferCompletion.blockedReceive(auth.state)) return;
                File target = service.receivedFile(peer, packet, attachment);
                if (service.storage.exists(target) || service.storage.saved(target) != null) return;
                String key = fileKey(peer, packet, file, false);
                boolean hadFile = service.receivedBefore.contains(key) || auth != null && wasStored(auth.state);
                if (!queued && hadFile) return;
                LanNode.Peer source = service.store.findPeer(peer);
                if (source == null || !service.receivedFileOperations.add(target)) return;
                try {
                    String status = hadFile ? "本机文件已删除" : "已取消 · 点击重试";
                    if (!service.store.transfer(key, peer, packet, 0, status)) return;
                    LanNode.discardPartial(source, packet, attachment, target);
                    if (hadFile) service.rememberReceivedBefore(key, false);
                    service.main.post(() -> {
                        if (!service.stopped) {
                            service.transfers.restoreProgress(new ChatStore.TransferState(key, 0, status));
                            service.changed();
                        }
                    });
                } finally { service.receivedFileOperations.remove(target); }
            } catch (IOException error) {
                service.fail(error);
            }
        });
    }
    void pauseFile(String peer, long packet, long file) {
        FileProgress p = service.progress(peer, packet, file, false);
        boolean wasQueued = waiting.values().removeIf(
                r -> r.peer.id().equals(peer) && r.packet == packet && r.file.id == file);
        ReceiveRequest active = service.activeReceives.get(fileKey(peer, packet, file, false));
        if (active != null && active.cancelRequested) return;
        if (active != null && active.peer.id().equals(peer) && active.packet == packet && active.file.id == file) {
            LanNode.Transfer task = active.task;
            if (task != null) task.pause();
            discardReceiveBatch(active);
        } else if (p != null && p.task != null && TransferStage.active(p.state)) {
            p.task.pause();
        } else if (wasQueued || (p != null && TransferStage.active(p.state))) {
            service.fileProgress(peer, packet, file, false, p == null ? 0 : p.percent, "已暂停", null);
        }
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
            // 新增额度可立即认领手动项；工作线程在打开连接之前仍复核同一条数据库记录。
            return r.admission != Admission.AUTOMATIC || service.storage.automatic() || p != null && p.state.equals("排队中");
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
        String batchKey = peer.id() + ":" + packet;
        if (rejections.containsKey(batchKey) || rejections.containsKey(batchKey + ":" + file.id)) return;
        if(autoRetry&&(!service.storage.autoRetry()||service.node==null||!peer.online||!service.node.isPeerTrusted(peer)))return;
        if(service.incomingOfferCanceled(peer.id(),packet,file.id))return;
        File target=service.receivedFile(peer,packet,file);
        if(service.receivedFileOperations.contains(target)) {
            ReceiveRequest current=service.activeReceives.get(fileKey(peer.id(),packet,file.id,false));
            if(current==null||!current.peer.id().equals(peer.id())||current.packet!=packet||current.file.id!=file.id)service.showError("此文件正在处理，请完成后再接收");
            return;
        }
        String receiveKey = fileKey(peer.id(), packet, file.id, false);
        FileProgress before = service.progress(peer.id(), packet, file.id, false);
        if (before != null && IncomingOfferCompletion.blockedReceive(before.state)) {
            waiting.remove(target.getName());
            return;
        }
        if (service.activeReceives.size() >= service.concurrentReceiveLimit()) {
            if (service.activeReceives.containsKey(receiveKey)) return;
            int pendingLimit = SendFiles.limit(
                    service.getSharedPreferences("settings", Context.MODE_PRIVATE), "pending_file_limit", 10000);
            if (!waiting.containsKey(target.getName()) && waiting.size() >= pendingLimit) {
                service.showError("待接收文件已达设置上限，请处理已有任务或在设置中调大");
                return;
            }
            ReceiveRequest existing = waiting.get(target.getName());
            if (existing != null && existing.admission == Admission.CHECKING) {
                if (!autoRetry) existing.autoRetry = false;
                return;
            }
            ReceiveRequest queued = new ReceiveRequest(peer, packet, file);
            queued.autoRetry = autoRetry;
            queued.admission = Admission.CHECKING;
            // 先移走旧条目，避免 putAll 把用户刚接管的手动来源覆盖回自动重试。
            waiting.remove(target.getName());
            LinkedHashMap<String, ReceiveRequest> reordered = new LinkedHashMap<>();
            reordered.put(target.getName(), queued);
            reordered.putAll(waiting);
            waiting.clear();
            waiting.putAll(reordered);
            if (!service.queue(() -> {
                ChatStore.TransferState saved;
                try { saved = service.store.incomingFile(peer.id(), packet, file.id); }
                catch (RuntimeException error) {
                    service.main.post(() -> waiting.remove(target.getName(), queued));
                    throw error;
                }
                service.main.post(() -> {
                    if (service.stopped || waiting.get(target.getName()) != queued) return;
                    if (saved == null || IncomingOfferCompletion.blockedReceive(saved.state)) {
                        waiting.remove(target.getName());
                        if (saved != null) service.transfers.restoreProgress(saved);
                    } else {
                        queued.admission = Admission.READY;
                        if (wasStored(saved.state)) service.rememberReceivedBefore(receiveKey, true);
                        int percent = before == null ? saved.percent : before.percent;
                        service.fileProgress(peer.id(), packet, file.id, false, percent, "排队中", null);
                    }
                    drain();
                });
            })) waiting.remove(target.getName(), queued);
            return;
        }
        if(!service.receivedFileOperations.add(target)){service.showError("此文件正在处理，请完成后再接收");return;}
        waiting.remove(target.getName());
        if (before != null && wasStored(before.state)) service.rememberReceivedBefore(receiveKey, true);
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
            ChatStore.TransferState authState = service.io.submit(
                    () -> service.store.incomingFile(peer.id(), packet, file.id)).get();
            if (authState == null) return;
            if (IncomingOfferCompletion.blockedReceive(authState.state)) {
                service.main.post(() -> {
                    if (service.receiveCurrent(epoch)) service.transfers.restoreProgress(authState);
                });
                return;
            }
            if (wasStored(authState.state)) service.rememberReceivedBefore(receiveKey, true);
            if (before == null) last[0] = authState.percent;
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
                FileProgress saved = service.fileProgress(peer.id(), packet, file.id, false, 100, "已保存", null);
                if (saved != null) saved.openUri = openUri;
            });
            } catch(LanNode.OfferRevokedException e) {
                if(request.rejected)return;
                offerCanceled(peer, packet, file.id);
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
            boolean rejectedBatch = false;
            try {
                boolean saved=service.storage.exists(target),wasBefore=service.receivedBefore.contains(receiveKey);
                if (request.rejected) {
                    if (!request.rejectWholeOffer) rejectIncomingOffer(peer, packet, file.id);
                    else if (finishBatch) rejectIncomingOffer(peer, packet, null);
                }
                else if (request.offerCanceled) finishIncomingOffer(peer,packet,"对方已取消发送",null,file.id);
                else if (request.cancelRequested) {
                    String status = saved ? "已保存" : wasBefore ? "本机文件已删除" : "已取消 · 点击重试";
                    if (!service.store.transfer(receiveKey, peer.id(), packet, saved ? 100 : 0, status)) return;
                }
                if (!saved && (!request.rejectWholeOffer || finishBatch)) LanNode.discardPartial(peer, packet, file, target);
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
                        if (!service.stopped) service.fileProgress(peer.id(), packet, file.id, false, 0, ended, null);
                    };
                }
                if (finishBatch && batch.done != null) batch.done.run();
                else if (!request.rejectWholeOffer && request.afterReject != null) request.afterReject.run();
                rejectedBatch = finishBatch;
            } catch (IOException e) { service.fail(e); }
            finally {
                Runnable completed = outcome;
                boolean removeSelected = rejectedBatch;
                service.main.post(() -> {
                    if (finishBatch) rejections.remove(batchKey, batch);
                    if (removeSelected) for (Runnable delete : batch.deletions.values()) service.queue(delete);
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
        String scope = fileId == null ? batchKey : batchKey + ":" + fileId;
        PendingRejection pending = rejections.get(batchKey);
        if (pending == null) pending = rejections.get(scope);
        if (pending != null) {
            if (fileId != null && done != null) pending.deletions.putIfAbsent(fileId, done);
            return;
        }
        PendingRejection operation = new PendingRejection(done);
        rejections.put(scope, operation);
        boolean hadWriter = service.activeReceives.values().stream().anyMatch(request -> request.packet == packet
                && request.peer.id().equals(peer.id()) && (fileId == null || request.file.id == fileId));
        boolean queued = service.queue(() -> {
            boolean posted = false;
            try {
                if (!finishIncomingOffer(peer, packet, IncomingOfferCompletion.REFUSED, null, fileId)) return;
                posted = service.main.post(() -> finishCommittedRejection(peer, packet, fileId, scope, operation, hadWriter));
            } finally {
                if (!posted) service.main.post(() -> {
                    if (rejections.remove(scope, operation)) drain();
                });
            }
        });
        if (!queued) rejections.remove(scope, operation);
    }

    private void finishCommittedRejection(LanNode.Peer peer, long packet, Integer fileId,
                                          String scope, PendingRejection operation, boolean hadWriter) {
        if (service.stopped) {
            rejections.remove(scope, operation);
            return;
        }
        waiting.values().removeIf(r -> r.peer.id().equals(peer.id()) && r.packet == packet
                && (fileId == null || r.file.id == fileId));
        boolean whole = fileId == null;
        Runnable done = !whole && operation.done == null ? operation.deletions.get(fileId) : operation.done;
        boolean active = false;
        for (ReceiveRequest request : service.activeReceives.values()) {
            if (request.packet != packet || !request.peer.id().equals(peer.id())
                    || (!whole && request.file.id != fileId)) continue;
            if (whole) {
                operation.remaining.add(request);
                if (request.afterReject != null) operation.deletions.put(request.file.id, request.afterReject);
            }
            active = true;
            request.rejectWholeOffer |= whole;
            request.rejected = true;
            if (fileId != null && done != null) request.afterReject = done;
            if (request.task != null) request.task.close();
            discardReceiveBatch(request);
        }
        if (!whole || !active) rejections.remove(scope, operation);
        if (active) return;
        service.queue(() -> {
            // 写线程可能在事务与主线程回调之间完成，通知前按最终文件再合并一次。
            if (hadWriter) rejectIncomingOffer(peer, packet, fileId);
            else notifyRejection(peer, packet, fileId);
            if (done != null) done.run();
            if (whole) for (Runnable delete : operation.deletions.values()) delete.run();
        });
    }
    private void rejectIncomingOffer(LanNode.Peer peer,long packet,Integer fileId) {
        if (finishIncomingOffer(peer, packet, IncomingOfferCompletion.REFUSED, null, fileId)) notifyRejection(peer, packet, fileId);
    }
    private void notifyRejection(LanNode.Peer peer, long packet, Integer fileId) {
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
        service.transfers.commitIncoming(epoch, () -> {
            Runnable finish = IncomingOfferCompletion.commit(service, peer, packet,
                    IncomingOfferCompletion.CANCELED, null, fileId, key);
            synchronized (service.canceledIncomingOffers) {
                service.canceledIncomingOffers.put(key, true);
                if (service.canceledIncomingOffers.size() > 2048)
                    service.canceledIncomingOffers.remove(service.canceledIncomingOffers.keySet().iterator().next());
            }
            for (ReceiveRequest active : service.activeReceives.values()) {
                if (!active.peer.id().equals(peer.id()) || active.packet != packet
                        || fileId != null && active.file.id != fileId) continue;
                active.offerCanceled = true;
                if (active.task != null) active.task.close();
                discardReceiveBatch(active);
            }
            service.main.post(() -> {
                if (service.stopped) return;
                waiting.values().removeIf(r -> r.peer.id().equals(peer.id()) && r.packet == packet
                        && (fileId == null || r.file.id == fileId));
                service.changed();
            });
            return finish;
        }, Runnable::run);
    }
    void finishIncomingOffer(LanNode.Peer peer,long packet,String state,ReceiveRequest exiting) {
        finishIncomingOffer(peer,packet,state,exiting,null);
    }
    boolean finishIncomingOffer(LanNode.Peer peer,long packet,String state,ReceiveRequest exiting,Integer fileId) {
        Runnable completed = IncomingOfferCompletion.commit(service, peer, packet, state, exiting, fileId, null);
        if (completed == null) return false;
        completed.run();
        return true;
    }
}
