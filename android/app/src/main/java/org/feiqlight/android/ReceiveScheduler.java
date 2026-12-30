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
    private interface ReceiveUpdate { void accept(int percent, String label, ReceiveRetry policy); }
    private final ChatService service;
    private final LinkedHashMap<String,ReceiveRequest> waiting;
    private final Map<String, PendingRejection> rejections = new java.util.concurrent.ConcurrentHashMap<>();
    final RejectionOutbox outbox;

    private static final class PendingRejection {
        final LanNode.Peer peer;
        final long packet;
        final Integer fileId;
        final String scope;
        final Set<ReceiveRequest> remaining = new HashSet<>();
        final Set<File> heldFiles = new HashSet<>();
        final Map<Integer, Runnable> deletions = new LinkedHashMap<>();
        Runnable batchDone;
        IncomingBatchState.BatchOutcome initial;

        PendingRejection(LanNode.Peer peer, long packet, Integer fileId, String scope, Runnable done) {
            this.peer = peer;
            this.packet = packet;
            this.fileId = fileId;
            this.scope = scope;
            whenFinished(fileId, done);
        }

        void whenFinished(Integer selected, Runnable action) {
            if (action == null) return;
            if (selected != null) deletions.putIfAbsent(selected, action);
            else if (batchDone == null) batchDone = action;
        }

        boolean includes(ReceiveRequest request) {
            return packet == request.packet && peer.id().equals(request.peer.id())
                    && (fileId == null || fileId == request.file.id);
        }
    }

    ReceiveScheduler(ChatService service,LinkedHashMap<String,ReceiveRequest> waiting) {
        this.service = service;
        outbox = new RejectionOutbox(service);
        this.waiting=waiting;
    }

    void discardReceiveBatch(ReceiveRequest request) {
        LanNode current=service.node;if(current!=null&&request!=null)current.discardFileBatch(request.task);
    }
    void cancelFile(String peer, long packet, long file) {
        LanNode.Peer sender = sender(peer, packet, file);
        if (sender != null) clearPause(sender, packet, (int) file);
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
        cancelInactive(peer, packet, file, queued, null);
    }

    void cancelInactive(String peer, long packet, long file, boolean queued, Runnable done) {
        boolean accepted = service.queue(() -> {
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
                // 暂停或中断的重收已离队，曾保存标记只决定取消后恢复的状态。
                boolean stored = auth != null && wasStored(auth.state);
                if (!queued && stored) return;
                boolean hadFile = stored || service.receivedBefore.contains(key);
                LanNode.Peer source = service.store.findPeer(peer);
                if (source == null) {
                    service.showError("联系人已移除，请重新添加后操作");
                    return;
                }
                clearPause(source, packet, (int) file);
                if (!service.receivedFileOperations.add(target)) return;
                try {
                    String status = hadFile ? "本机文件已删除" : "已取消 · 点击重试";
                    if (!service.store.transfer(key, peer, packet, 0, status, false, ReceiveRetry.STOPPED)) return;
                    if (hadFile) service.rememberReceivedBefore(key, false);
                    service.main.post(() -> {
                        if (!service.stopped) {
                            service.transfers.restoreProgress(new ChatStore.TransferState(key, 0, status));
                            service.changed();
                        }
                    });
                    LanNode.discardPartial(source, packet, attachment, target);
                } finally { service.receivedFileOperations.remove(target); }
            } catch (IOException error) {
                service.fail(error);
            } finally {
                if (done != null) service.main.post(done);
            }
        });
        if (!accepted && done != null) done.run();
    }
    private LanNode.Peer sender(String peer, long packet, long file) {
        ReceiveRequest active = service.activeReceives.get(fileKey(peer, packet, file, false));
        if (active != null) return active.peer;
        for (ReceiveRequest queued : waiting.values()) {
            if (queued.packet == packet && queued.file.id == file && queued.peer.id().equals(peer)) return queued.peer;
        }
        for (ChatStore.Conversation contact : service.conversations) {
            if (contact.peer.id().equals(peer)) return contact.peer;
        }
        return null;
    }

    void clearPause(LanNode.Peer peer, long packet, Integer fileId) {
        LanNode current = service.node;
        if (current != null) current.cancelPendingPause(peer, packet, fileId);
    }

    void pauseFile(String peer, long packet, long file) {
        if (service.stopped || service.disconnecting || rejecting(peer, packet, (int) file)) return;
        LanNode.Peer sender = sender(peer, packet, file);
        FileProgress p = service.progress(peer, packet, file, false);
        boolean wasQueued = waiting.values().removeIf(
                r -> r.peer.id().equals(peer) && r.packet == packet && r.file.id == file);
        ReceiveRequest active = service.activeReceives.get(fileKey(peer, packet, file, false));
        if (active != null && (active.cancelRequested || active.rejected || active.connectionInterrupted
                || active.offerCanceled || active.task != null && active.task.isCancelled())) return;
        if (active != null && active.peer.id().equals(peer) && active.packet == packet && active.file.id == file) {
            LanNode.Transfer task = active.task;
            if (task != null) task.pause();
            discardReceiveBatch(active);
        } else if (p != null && p.task != null && TransferStage.active(p.state)) {
            p.task.pause();
        } else if (wasQueued || (p != null && TransferStage.active(p.state))) {
            service.transfers.receiveProgress(peer, packet, file, p == null ? 0 : p.percent, "已暂停", 0, null, ReceiveRetry.STOPPED);
        } else return;
        LanNode current = service.node;
        if (current != null && sender != null) current.notifyReceivePaused(sender, packet, (int) file);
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

    void enqueue(LanNode.Peer peer, LanNode.Message message) {
        for (Protocol.Attachment file : message.files) {
            if (service.incomingOfferCanceled(peer.id(), message.number, file.id)) continue;
            if (service.activeReceives.containsKey(fileKey(peer.id(), message.number, file.id, false))) continue;
            File local = service.receivedFile(peer, message.number, file);
            if (service.receivedFileOperations.contains(local)) continue;
            String key = local.getName();
            if (waiting.containsKey(key)) continue;
            if (waiting.size() >= SendFiles.limit(service.getSharedPreferences("settings", Context.MODE_PRIVATE),
                    "pending_file_limit", 10000)) {
                service.showError("待接收文件已达设置上限，可调大上限后从传输任务继续");
                break;
            }
            clearPause(peer, message.number, file.id);
            waiting.put(key, new ReceiveRequest(peer, message.number, file));
        }
        drain();
    }
    void drain() {
        if(service.stopped||service.disconnecting||!service.online()||waiting.isEmpty()) return;
        waiting.values().removeIf(r->service.incomingOfferCanceled(r.peer.id(),r.packet,r.file.id));
        if(!service.storage.autoRetry())waiting.values().removeIf(request->{
            if(!request.autoRetry)return false;
            if (request.admission == Admission.AUTOMATIC) return true;
            FileProgress progress=service.progress(request.peer.id(),request.packet,request.file.id,false);
            service.transfers.receiveProgress(request.peer.id(), request.packet, request.file.id,
                    progress == null ? 0 : progress.percent, "连接已断开", 0, null, ReceiveRetry.INTERRUPTED);
            return true;
        });
        while(service.activeReceives.size()<service.concurrentReceiveLimit()) {
        ReceiveRequest next=waiting.values().stream().filter(r->{
            if (rejecting(r.peer.id(), r.packet, r.file.id)) return false;
            if(service.receivedFileOperations.contains(service.receivedFile(r.peer,r.packet,r.file)))return false;
            if(r.autoRetry&&(!r.peer.online||!service.node.isPeerTrusted(r.peer)))return false;
            // 新增额度可立即认领手动项；工作线程在打开连接之前仍复核同一条数据库记录。
            return r.admission != Admission.AUTOMATIC || service.storage.automatic();
        }).findFirst().orElse(null);
        if(next==null)break;
        int before=waiting.size();receive(next.peer,next.packet,next.file,next.autoRetry);
        if(before==waiting.size())break;
        }
    }
    void networkReset() {
        for (ReceiveRequest request : waiting.values()) {
            FileProgress progress = service.progress(request.peer.id(), request.packet, request.file.id, false);
            // 手动接收从点击起就已入队，此时数据库核验或「排队中」的界面回调可能还在等待。
            if (request.admission != Admission.AUTOMATIC) {
                service.transfers.receiveProgress(request.peer.id(), request.packet, request.file.id,
                        progress == null ? 0 : progress.percent, "连接已断开", 0, null, ReceiveRetry.INTERRUPTED);
            }
        }
        waiting.clear();
        for(ReceiveRequest request:service.activeReceives.values())if(request.task!=null&&!request.task.isCancelled()){
            // 系统断连保留断点，但不能伪装为用户暂停，否则自动恢复会永久跳过。
            request.connectionInterrupted=true;
            FileProgress progress=service.progress(request.peer.id(),request.packet,request.file.id,false);
            service.transfers.receiveProgress(request.peer.id(), request.packet, request.file.id,
                    progress == null ? 0 : progress.percent, "连接已断开", 0, null, ReceiveRetry.INTERRUPTED);
            request.task.pause();
        }
    }
    private PendingRejection pending(String peer, long packet, Integer fileId) {
        String batch = peer + ":" + packet;
        PendingRejection single = fileId == null ? null : rejections.get(batch + ":" + fileId);
        return single != null ? single : rejections.get(batch);
    }

    boolean rejecting(String peer, long packet, int fileId) {
        return pending(peer, packet, fileId) != null;
    }

    boolean joinRejection(String peer, long packet, Integer fileId, Runnable done) {
        PendingRejection operation = pending(peer, packet, fileId);
        if (operation == null) return false;
        operation.whenFinished(fileId, done);
        return true;
    }

    void receive(LanNode.Peer peer,long packet,Protocol.Attachment file,boolean autoRetry) {
        if (rejecting(peer.id(), packet, file.id)) return;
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
            clearPause(peer, packet, file.id);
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
                    service.main.post(() -> {
                        if (waiting.remove(target.getName(), queued)) {
                            service.transfers.resumed.update(receiveKey, null);
                            service.changed();
                            drain();
                        }
                    });
                    throw error;
                }
                service.main.post(() -> {
                    if (service.stopped || waiting.get(target.getName()) != queued) return;
                    if (saved == null || IncomingOfferCompletion.blockedReceive(saved.state)) {
                        waiting.remove(target.getName());
                        if (saved != null) service.transfers.restoreProgress(saved);
                        else service.transfers.resumed.update(receiveKey, null);
                    } else {
                        queued.admission = Admission.READY;
                        if (wasStored(saved.state)) service.rememberReceivedBefore(receiveKey, true);
                        int percent = before == null ? saved.percent : before.percent;
                        service.transfers.receiveProgress(peer.id(), packet, file.id, percent, "排队中", 0, null, ReceiveRetry.ACTIVE);
                    }
                    drain();
                });
            })) waiting.remove(target.getName(), queued);
            return;
        }
        if(!service.receivedFileOperations.add(target)){service.showError("此文件正在处理，请完成后再接收");return;}
        clearPause(peer, packet, file.id);
        waiting.remove(target.getName());
        if (before != null && wasStored(before.state)) service.rememberReceivedBefore(receiveKey, true);
        ReceiveRequest request=new ReceiveRequest(peer,packet,file);long epoch=service.receiveEpoch();
        service.receiveJob(request,task->{
            if(service.incomingOfferCanceled(peer.id(),packet,file.id))request.offerCanceled=true;
            if(autoRetry)task.requireTrustedPeer();
            if(request.offerCanceled||request.rejected)task.close();
            ReceiveUpdate progress = (percent, state, policy) -> service.main.post(() -> {
                if (service.receiveCurrent(epoch) && !request.offerCanceled && !request.rejected
                        && (!request.connectionInterrupted || policy == ReceiveRetry.INTERRUPTED || "已保存".equals(state)))
                    service.transfers.receiveProgress(peer.id(), packet, file.id, percent, state, 0,
                            policy == ReceiveRetry.ACTIVE ? task : null, policy);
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
            progress.accept(last[0], "连接中 · 点击取消", ReceiveRetry.ACTIVE);
            File dir=service.directory("received");
            if(!service.storage.exists(target)) {
                if (service.storage.saved(target) != null) throw new ReceivedStorage.UnavailableException();
                long partial=LanNode.partialLength(peer,packet,file,target);
                LanNode.requireSpace(dir,file.size-(partial<=file.size?partial:0));
                task.retryOnStall = service.storage.autoRetry();
                service.requireNode().receiveFile(peer,packet,file,target,task,new LanNode.Progress() {
                    private boolean verifying;
                    @Override public void update(int percent) { update(percent,0); }
                    @Override public void update(int percent,double bytesPerSecond) {
                        last[0]=percent;
                        if(verifying)return;
                        service.main.post(()->{
                            if(service.receiveCurrent(epoch)&&!request.offerCanceled
                                && !request.rejected && !request.connectionInterrupted)
                                service.transfers.receiveProgress(peer.id(), packet, file.id, percent,
                                        "接收中 · 点击取消", bytesPerSecond, task, ReceiveRetry.ACTIVE);
                        });
                    }
                    @Override public void stage(String value) { verifying=true;last[0]=100;progress.accept(100,value,ReceiveRetry.ACTIVE); }
                });
            }
            progress.accept(100, "保存中 · 点击取消", ReceiveRetry.ACTIVE);
            Uri exported=target.isFile()?service.storage.save(target,file.name,file.relativePath,task):service.storage.saved(target);
            Uri openUri=exported!=null?exported:ReceivedFileProvider.uri(service,target,file.name);
            service.main.post(()->{
                if(!service.receiveCurrent(epoch)||request.offerCanceled||request.rejected)return;
                clearPause(peer, packet, file.id);
                FileProgress saved = service.transfers.receiveProgress(peer.id(), packet, file.id,
                        100, "已保存", 0, null, ReceiveRetry.STOPPED);
                if (saved != null) saved.openUri = openUri;
            });
            } catch(LanNode.OfferRevokedException e) {
                if(request.rejected)return;
                offerCanceled(peer, packet, file.id);
            } catch(Exception e) {
                if(request.offerCanceled||request.rejected)return;
                String failure="接收失败 · 点击续传："+e.getMessage();
                if(e instanceof SecureIdentity.TrustException)failure="设备身份核对未通过";
                else if (e instanceof SecurityException || e instanceof ReceivedStorage.UnavailableException)
                    failure = ReceivedStorage.UNAVAILABLE;
                // 主动取消的终态由清理回调发布，不能在断点仍被占用时先显示可重试。
                if (!request.cancelRequested) {
                    int percent = target.isFile() ? 100
                            : task.isPaused() ? last[0] : task.isCancelled() ? 0 : last[0];
                    String state = target.isFile() ? "已保存" : request.connectionInterrupted ? "连接已断开"
                            : task.isPaused() ? "已暂停" : task.isCancelled() ? "已取消 · 点击重试" : failure;
                    boolean retryable = !target.isFile() && (request.connectionInterrupted || !task.isPaused() && !task.isCancelled()
                            && !(e instanceof SecureIdentity.TrustException) && !(e instanceof SecurityException)
                            && !(e instanceof ReceivedStorage.UnavailableException));
                    progress.accept(percent, state, retryable ? ReceiveRetry.INTERRUPTED : ReceiveRetry.STOPPED);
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
        if (request.rejected) {
            PendingRejection owner = pending(peer.id(), packet, file.id);
            if (owner != null && owner.remaining.remove(request) && owner.remaining.isEmpty()) {
                // 等 receiveJob 从 activeReceives 注销末项，事务才能清理这一项的断点。
                service.main.post(() -> finishRejection(owner, true));
            }
            return;
        }
        // 文件清理与最终状态回写结束后才放行重新接收，避免旧收尾覆盖新任务。
        Runnable release = () -> {
            service.receivedFileOperations.remove(target);
            if (!service.stopped) drain();
        };
        if (!request.offerCanceled && !request.cancelRequested) {
            service.main.post(release);
            return;
        }
        boolean queued = service.queue(() -> {
            Runnable outcome = () -> { };
            try {
                boolean saved=service.storage.exists(target),wasBefore=service.receivedBefore.contains(receiveKey);
                if (request.offerCanceled) finishIncomingOffer(peer,packet,"对方已取消发送",null,file.id);
                else if (request.cancelRequested) {
                    String status = saved ? "已保存" : wasBefore ? "本机文件已删除" : "已取消 · 点击重试";
                    if (!service.store.transfer(receiveKey, peer.id(), packet, saved ? 100 : 0,
                            status, false, ReceiveRetry.STOPPED)) return;
                }
                if (!saved) LanNode.discardPartial(peer, packet, file, target);
                service.rememberReceivedBefore(receiveKey, false);
                if(saved) {
                    // 拒绝或取消晚于落盘：文件已保留，被标记拦下的「已保存」终态在此补发，卡片不能停在「保存中」。
                    outcome = () -> {
                        if (!service.stopped) service.transfers.receiveProgress(peer.id(), packet, file.id, 100,
                                "已保存", 0, null, ReceiveRetry.STOPPED);
                    };
                } else {
                    String ended = wasBefore ? "本机文件已删除"
                            : request.offerCanceled ? "对方已取消发送" : "已取消 · 点击重试";
                    outcome = () -> {
                        if (!service.stopped) service.transfers.receiveProgress(peer.id(), packet, file.id, 0,
                                ended, 0, null, ReceiveRetry.STOPPED);
                    };
                }
            } catch (IOException e) { service.fail(e); }
            finally {
                Runnable completed = outcome;
                service.main.post(() -> {
                    release.run();
                    completed.run();
                });
            }
        });
        if (!queued) release.run();
    }

    void reject(LanNode.Peer peer,long packet) {
        reject(peer,packet,null);
    }
    void reject(LanNode.Peer peer,long packet,Integer fileId) {
        reject(peer,packet,fileId,null);
    }
    void reject(LanNode.Peer peer,long packet,Integer fileId,Runnable done) {
        clearPause(peer, packet, fileId);
        String batchKey = peer.id() + ":" + packet;
        String scope = fileId == null ? batchKey : batchKey + ":" + fileId;
        if (joinRejection(peer.id(), packet, fileId, done)) return;
        PendingRejection operation = new PendingRejection(peer, packet, fileId, scope, done);
        rejections.put(scope, operation);
        boolean hadWriter = service.activeReceives.values().stream().anyMatch(operation::includes);
        boolean queued = service.queue(() -> {
            boolean posted = false;
            try {
                IncomingOfferCompletion.Committed committed = commitRejection(operation);
                if (committed == null) return;
                operation.initial = committed.batch;
                posted = service.main.post(() -> stopRejectedWriters(operation, hadWriter));
            } finally {
                if (!posted) service.main.post(() -> releaseRejection(operation, false));
            }
        });
        if (!queued) releaseRejection(operation, false);
    }

    private IncomingOfferCompletion.Committed commitRejection(PendingRejection operation) {
        IncomingOfferCompletion.Committed committed = IncomingOfferCompletion.commit(service, operation.peer,
                operation.packet, IncomingOfferCompletion.REFUSED, null, operation.fileId, null);
        if (committed != null) committed.run();
        return committed;
    }

    private void stopRejectedWriters(PendingRejection operation, boolean hadWriter) {
        if (rejections.get(operation.scope) != operation) return;
        if (service.stopped) {
            releaseRejection(operation, false);
            return;
        }
        waiting.values().removeIf(operation::includes);
        if (operation.fileId == null) {
            // 整批事务成功才接管各单项。整批写失败时，原单项仍能独立收尾。
            Iterator<PendingRejection> iterator = rejections.values().iterator();
            while (iterator.hasNext()) {
                PendingRejection single = iterator.next();
                if (single.fileId == null || single.packet != operation.packet
                        || !single.peer.id().equals(operation.peer.id())) continue;
                single.deletions.forEach(operation.deletions::putIfAbsent);
                operation.heldFiles.addAll(single.heldFiles);
                iterator.remove();
            }
        }
        for (ReceiveRequest request : service.activeReceives.values()) {
            if (!operation.includes(request)) continue;
            operation.remaining.add(request);
            operation.heldFiles.add(service.receivedFile(request.peer, request.packet, request.file));
            if (request.rejected) continue;
            request.rejected = true;
            if (request.task != null) request.task.close();
            discardReceiveBatch(request);
        }
        if (operation.remaining.isEmpty()) finishRejection(operation, hadWriter || !operation.heldFiles.isEmpty());
    }

    private void finishRejection(PendingRejection operation, boolean recheck) {
        if (rejections.get(operation.scope) != operation) return;
        boolean queued = service.queue(() -> {
            boolean completed = false;
            try {
                IncomingBatchState.BatchOutcome batch = operation.initial;
                // 首次事务清空邀请时已确认所有写线程退出，清空后的记录没有可再次聚合的附件。
                if (recheck && (batch == null || !batch.clearFiles)) {
                    IncomingOfferCompletion.Committed finalState = commitRejection(operation);
                    if (finalState == null) return;
                    batch = finalState.batch;
                }
                notifyRejection(operation, batch);
                completed = true;
            } finally {
                boolean success = completed;
                service.main.post(() -> releaseRejection(operation, success));
            }
        });
        if (!queued) releaseRejection(operation, false);
    }

    private void releaseRejection(PendingRejection operation, boolean completed) {
        if (!rejections.remove(operation.scope, operation)) return;
        service.receivedFileOperations.removeAll(operation.heldFiles);
        if (completed && !service.stopped) {
            if (operation.batchDone != null) service.queue(operation.batchDone);
            for (Runnable deletion : operation.deletions.values()) service.queue(deletion);
        }
        drain();
    }

    void stopRejections() {
        for (PendingRejection operation : new ArrayList<>(rejections.values())) releaseRejection(operation, false);
    }

    private void notifyRejection(PendingRejection operation, IncomingBatchState.BatchOutcome batch) {
        if (batch == null || batch.refusedCount == 0 || service.stopped) return;
        for (IncomingBatchState.ItemOutcome item : batch.items) {
            if ((operation.fileId == null || operation.fileId == item.id) && IncomingOfferCompletion.REFUSED.equals(item.nextState)) {
                outbox.notifyRejection(operation.peer, operation.packet);
                return;
            }
        }
    }
    void offerCanceled(LanNode.Peer peer, long packet) { offerCanceled(peer, packet, null); }
    void offerCanceled(LanNode.Peer peer, long packet, Integer fileId) {
        offerCanceled(peer, packet, fileId, service.receiveEpoch());
    }

    void offerCanceled(LanNode.Peer peer, long packet, Integer fileId, long epoch) {
        if (!service.currentConnection(epoch)) throw new IllegalStateException("取消通知所属连接已结束");
        clearPause(peer, packet, fileId);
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
