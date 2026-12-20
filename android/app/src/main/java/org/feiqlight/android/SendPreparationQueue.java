package org.feiqlight.android;

import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import org.feiqlight.android.core.*;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.feiqlight.android.ChatService.checkTransfer;

/** 运行队列持有临时授权；来源草稿独立落盘，重启后由用户决定重发或丢弃。 */
final class SendPreparationQueue {
    private final ChatService service;
    private final ArrayDeque<ChatService.QueuedTransfer> queued;
    final ExecutorService captureWorker = Executors.newSingleThreadExecutor();
    final java.util.concurrent.atomic.AtomicLong capturedBytes = new java.util.concurrent.atomic.AtomicLong();
    final Set<File> unpublishedCopies = java.util.concurrent.ConcurrentHashMap.newKeySet();
    enum Phase { ACTIVE, STOPPING, DRAFT, DISCARDED }
    static final class Preparation {
        final String id, peer, title;
        final LanNode node;
        final LanNode.Peer target;
        volatile int items;
        volatile boolean awaitingContinue;
        List<SendFiles.Entry> folder;
        volatile Boolean directFolder;
        volatile int epoch, submitted;
        final boolean trusted;
        final LanNode.Message reply;
        volatile LanNode.Transfer task;
        volatile boolean canceled, waiting;
        volatile SendDocumentBatch capture;
        boolean lastOnline;
        int attempts, attemptEpoch;
        long nextAttempt;
        String state="本地准备中 · 尚未发送";
        volatile Phase phase = Phase.ACTIVE;
        List<Uri> uris = Collections.emptyList();
        volatile List<String> names = Collections.emptyList();
        volatile Map<Uri, Uri> previews = Collections.emptyMap();
        int previewRevision;
        volatile String failure;
        Uri tree;
        String mime;
        Preparation(ChatService service, LanNode.Peer peer, String title, int items) {
            this(service, peer, title, items, UUID.randomUUID().toString(), service.replyTarget(peer.id()));
        }
        Preparation(ChatService service, LanNode.Peer peer, String title, int items, String id, LanNode.Message reply) {
            this.id = id;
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
            this.reply = reply;
        }
    }
    final List<Preparation> preparing=new java.util.concurrent.CopyOnWriteArrayList<>();
    final SendPreparationRecovery recovery;
    final SendPreparationDrafts drafts;
    List<Preparation> forPeer(String peer) {
        List<Preparation> result = new ArrayList<>();
        for (Preparation item : preparing) if (item.peer.equals(peer) && !item.canceled) result.add(item);
        return result;
    }
    private Preparation begin(LanNode.Peer target, String title, int count, List<Uri> uris, Uri tree,
            String mime, Preparation restored) {
        if (restored == null && forPeer(target.id()).size() >= 100) {
            service.showError("此会话的发送准备和草稿已达 100 批，请先处理已有批次");
            return null;
        }
        int limit = SendFiles.limit(service.getSharedPreferences("settings", 0), "pending_file_limit", 10000);
        if (preparing.stream().filter(item -> item.phase == Phase.ACTIVE)
                .mapToLong(item -> item.items).sum() + count > limit) {
            service.showError("本地准备队列已达待处理文件上限");
            return null;
        }
        Preparation item = restored == null ? new Preparation(service, target, title, count)
                : new Preparation(service, target, title, count, restored.id, restored.reply);
        item.uris = new ArrayList<>(uris);
        item.tree = tree;
        item.mime = mime;
        if (restored != null) {
            item.names = restored.names;
            item.previewRevision = restored.previewRevision + 1;
        }
        try {
            if (restored == null) drafts.write(item, false);
        } catch (IOException error) {
            service.showError(error.getMessage());
            return null;
        }
        if (restored != null) preparing.remove(restored);
        preparing.add(item);
        service.preparationAdded(target.id());
        return item;
    }
    void validate(Preparation item)throws IOException {
        if (item.canceled) throw new IOException("已取消发送");
        if (service.node != item.node || item.node == null) throw new IOException("连接已断开，请重新发送文件");
        if (item.trusted && !item.node.isPeerTrusted(item.target)) {
            throw new SecureIdentity.TrustException("设备信任已撤销，未提交发送");
        }
        if (item.waiting && !service.storage.autoRetry()) throw new IOException("自动重试已关闭，未发送的文件请重新发送");
        if (item.node.transportEpoch() != item.epoch) throw new LanNode.TransportUnavailableException("网络已切换，未提交发送");
    }
    private void finish(Preparation item) {
        Runnable remove = () -> {
            if (item.submitted == 0 && item.phase != Phase.DISCARDED && !service.stopped) {
                item.phase = Phase.DRAFT;
                item.canceled = false;
                item.waiting = false;
                item.folder = null;
                item.previews = Collections.emptyMap();
                item.previewRevision++;
                item.state = "未发送 · " + (item.failure == null ? "草稿已保留" : item.failure);
            } else preparing.remove(item);
            service.changed();
        };
        if (!service.queue(() -> service.main.post(remove))) service.main.post(remove);
    }
    boolean capturing() { return preparing.stream().anyMatch(item -> item.capture != null); }
    void cancel(String id) {
        Preparation item = preparing.stream().filter(value -> value.id.equals(id)).findFirst().orElse(null);
        if (item == null || item.canceled) return;
        boolean active = item.phase == Phase.ACTIVE;
        if (active) stop(item, "已取消发送");
        try {
            if (item.submitted == 0) drafts.remove(item.id);
            item.phase = Phase.DISCARDED;
            if (!active) preparing.remove(item);
        } catch (RuntimeException error) {
            item.failure = active ? "已停止发送，草稿删除失败" : "草稿删除失败，请检查存储空间后重试";
            if (!active) item.state = "未发送 · " + item.failure;
            service.showError(item.failure);
        }
        service.changed();
    }

    // 先阻止上线和后台回调续发，等原任务释放文件后再允许手动重发。
    void stop(Preparation item, String reason) {
        if (item.phase != Phase.ACTIVE) return;
        item.phase = Phase.STOPPING;
        item.canceled = true;
        item.failure = reason;
        if (item.capture != null) item.capture.cancelCapture();
        LanNode.Transfer task = item.task;
        if (task != null) task.close();
        for (ChatService.QueuedTransfer entry : new ArrayList<>(queued)) {
            if (entry.preparation != item) continue;
            queued.remove(entry);
            entry.cleanup.run();
        }
        service.changed();
        // 等当前批量取消操作全部完成，再启动剩余批次。
        service.main.post(this::startNext);
    }
    void cancelPeer(String peer) {
        for (Preparation item : preparing) {
            if (!item.peer.equals(peer)) continue;
            if (item.phase == Phase.DRAFT) item.state = "未发送 · 设备信任已撤销，请重新核对设备";
            else stop(item, "设备信任已撤销，请重新核对设备");
        }
        service.changed();
    }
    void retry(Preparation item) {
        if (item.phase != Phase.DRAFT || !preparing.contains(item)) return;
        if (service.node == null || service.stopped || service.disconnecting) {
            service.showError("请先连接局域网，草稿已保留");
            return;
        }
        if (!service.node.isPeerTrusted(item.target)) {
            item.state = "未发送 · 原设备的配对已失效，请重新核对设备";
            service.changed();
            service.showError("原设备的配对已失效，请重新核对设备后发送");
            return;
        }
        if (item.tree != null) {
            sendBatch(item.target, item.tree,
                    task -> SendFiles.folder(service, item.tree, SendFiles.batchLimit(service), task), item);
        } else sendFiles(item.target, item.uris, item.mime, () -> {}, item);
    }
    void continueRemaining(Preparation item) {
        if (!item.awaitingContinue || item.canceled || !preparing.contains(item)) return;
        if (service.node != item.node || !item.node.isPeerTrusted(item.target)) {
            service.showError("原设备已断开或配对失效，请重新选择");
            return;
        }
        item.awaitingContinue = false;
        item.waiting = false;
        item.epoch = item.node.transportEpoch();
        item.node.refreshSendTarget(item.target, item.epoch);
        item.attempts = 0;
        item.nextAttempt = 0;
        item.state = "正在继续剩余文件";
        service.changed();
        startNext();
    }
    void cancelActive(){for(Preparation item:preparing)if(item.task!=null)cancel(item.id);}
    private void state(LanNode.Transfer task,String value){for(Preparation item:preparing)if(item.task==task&&!item.canceled)item.state=value;}
    private void stage(LanNode.Transfer task,String value){service.main.post(()->{if(!service.stopped&&service.transfer==task&&!task.isCancelled()){state(task,value);service.transferStatus=value;service.changed();}});}

    SendPreparationQueue(ChatService service,ArrayDeque<ChatService.QueuedTransfer> queued) {
        this.service=service;
        this.queued=queued;
        recovery = new SendPreparationRecovery(service, this);
        drafts = new SendPreparationDrafts(service);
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
        for (Iterator<ChatService.QueuedTransfer> it = queued.iterator(); it.hasNext();) {
            ChatService.QueuedTransfer next = it.next();
            Preparation item = next.preparation;
            if (item != null && !recovery.ready(item)) continue;
            it.remove();
            next.start.run();
            return true;
        }
        recovery.schedule();
        return false;
    }

    void cancelQueued() {
        recovery.close();
        for (Preparation item : preparing) {
            if (item.capture != null) stop(item, "发送已中断，草稿已保留");
        }
        while(!queued.isEmpty())queued.removeFirst().cleanup.run();
    }

    void networkReset() {
        service.transfers.dismissOutcome();
        for (Preparation item : preparing) {
            if (item.phase != Phase.ACTIVE) continue;
            if (item.node == null || item.node != service.node || item.epoch == item.node.transportEpoch()) continue;
            if (item.submitted > 0) continue;
            if (recovery.allowed(item)) {
                item.waiting = true;
                if (item.capture == null) item.state = "等待上线自动发送";
            } else stop(item, "网络已切换，草稿已保留");
        }
        for (ChatService.QueuedTransfer entry : new ArrayList<>(queued)) {
            if (entry.preparation == null) {
                queued.remove(entry);
                entry.cleanup.run();
            }
        }
        startNext();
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
        if (service.busy()) {
            release.run();
            service.showError("请等待当前文件任务完成后再发送输入法图片");
            return false;
        }
        return sendFile(peer,uri,mime,release);
    }
    private boolean sendFile(LanNode.Peer peer,Uri uri,String keyboardMime,Runnable finished) {
        return sendFiles(peer,Collections.singletonList(uri),keyboardMime,finished);
    }
    void sendFiles(LanNode.Peer peer,List<Uri> uris) { sendFiles(peer,uris,null,()->{}); }
    void sendFolder(LanNode.Peer peer, Uri tree) {
        try {
            DocumentGrants.get(service).retain(Collections.singleton(tree));
            sendBatch(peer, tree, task -> SendFiles.folder(service, tree, SendFiles.batchLimit(service), task), null);
        } catch (IOException error) {
            service.showError(error.getMessage());
        }
    }
    private interface BatchSource {List<SendFiles.Entry> read(LanNode.Transfer task)throws IOException;}
    private void sendBatch(LanNode.Peer peer, Uri tree, BatchSource source, Preparation restored) {
        Preparation preparation = begin(peer, "发送文件夹", 1, Collections.emptyList(), tree, null, restored);
        if (preparation == null) return;
        LanNode.Peer target = preparation.target;
        service.transferJob(task->{
            LanNode current = verify(preparation, task);
            if (preparation.folder == null) {
                stage(task, "正在展开文件夹");
                preparation.folder = source.read(task);
                preparation.items = preparation.folder.size();
            }
            List<SendFiles.Entry> entries = preparation.folder;
            int first = preparation.submitted;
            checkTransfer(task);
            validate(preparation);
            current.checkOfferCapacity(entries.size() - first);
            int sent = first;
            boolean checkedCopySpace = false;
            while (sent < entries.size()) {
                checkTransfer(task);
                validate(preparation);
                int end = SendFiles.batchEnd(entries, sent);
                List<SendFiles.Entry> slice = entries.subList(sent, end);
                if (preparation.directFolder != Boolean.FALSE) {
                    List<LanNode.Source> direct = new ArrayList<>(slice.size());
                    boolean allDirect = true;
                    for (SendFiles.Entry entry : slice) {
                        checkTransfer(task);
                        try { direct.add(new DocumentSource(service, entry.uri, tree, entry.relative, task)); }
                        catch (IOException unavailable) {
                            checkTransfer(task);
                            allDirect = false;
                            break;
                        }
                    }
                    if (allDirect) {
                        preparation.directFolder = Boolean.TRUE;
                        current.awaitSendSlot(task);
                        validate(preparation);
                        current.sendSources(target, direct, task, sent == 0 ? preparation.reply : null);
                        preparation.submitted = end;
                        sent = end;
                        service.main.post(() -> service.clearReply(target.id(), preparation.reply));
                        continue;
                    }
                    preparation.directFolder = Boolean.FALSE;
                }
                if (!checkedCopySpace) {
                    long total = 0;
                    for (SendFiles.Entry entry : entries.subList(sent, entries.size())) {
                        if (entry.size <= 0) continue;
                        if (entry.size > Long.MAX_VALUE - total) throw new IOException("所选文件总大小超出支持范围");
                        total += entry.size;
                    }
                    LanNode.requireSpace(service.directory("offers"), total);
                    checkedCopySpace = true;
                }
                List<File> copies = new ArrayList<>();
                Map<String, String> relatives = new HashMap<>();
                boolean published = false;
                try {
                    for (SendFiles.Entry entry : slice) {
                        checkTransfer(task);
                        String name = entry.relative.substring(entry.relative.lastIndexOf('/') + 1);
                        File dir = new File(service.directory("offers"), UUID.randomUUID().toString());
                        if (!dir.mkdir()) throw new IOException("无法暂存文件");
                        File copy = new File(dir, name);
                        copies.add(copy);
                        try (SendContentAccess content = new SendContentAccess(service, task);
                                InputStream in = content.open(entry.uri);
                                OutputStream out = new FileOutputStream(copy)) {
                            service.copy(in, out, task, LanNode.availableSpace(dir), "暂存空间不足");
                        }
                        relatives.put(copy.getCanonicalPath(), entry.relative);
                    }
                    stage(task, "等待批量确认空位");
                    current.awaitSendSlot(task);
                    validate(preparation);
                    current.sendFiles(target, copies, relatives, task, sent == 0 ? preparation.reply : null);
                    preparation.submitted += copies.size();
                    service.main.post(() -> service.clearReply(target.id(), preparation.reply));
                    published = true;
                    sent += copies.size();
                    final int done = sent;
                    service.main.post(() -> {
                        if (service.transfer == task) {
                            service.transferStatus = "邀请已发送 " + done + " / " + entries.size();
                            service.changed();
                        }
                    });
                } finally {
                    if (!published) {
                        for (File copy : copies) {
                            Files.deleteIfExists(copy.toPath());
                            Files.deleteIfExists(copy.getParentFile().toPath());
                        }
                    }
                }
            }
        },()->finish(preparation),"全部文件邀请已发送，接收状态见各文件","已取消，已发邀请保留",true,preparation);
    }
    private LanNode verify(Preparation item, LanNode.Transfer task) throws IOException {
        LanNode current = service.requireNode();
        validate(item);
        if (item.trusted && !current.refreshSendTarget(item.target, item.epoch)) {
            throw new LanNode.TransportUnavailableException("联系人离线，请等待对方重新上线");
        }
        stage(task, "等待设备身份验证");
        try {
            current.verifyPeer(item.target, task);
        } catch (SecureIdentity.TrustException refused) {
            if (item.trusted && item.epoch != current.transportEpoch() && current.isPeerTrusted(item.target)) {
                throw new LanNode.TransportUnavailableException("网络已切换，请等待原设备重新上线");
            }
            throw refused;
        } catch (IOException interrupted) {
            throw new LanNode.TransportUnavailableException(interrupted);
        }
        validate(item);
        return current;
    }

    private boolean sendFiles(LanNode.Peer peer, List<Uri> uris, String keyboardMime, Runnable release) {
        return sendFiles(peer, uris, keyboardMime, release, null);
    }
    private boolean sendFiles(LanNode.Peer peer, List<Uri> uris, String keyboardMime, Runnable release, Preparation restored) {
        int limit = SendFiles.batchLimit(service);
        if (uris == null || uris.isEmpty() || uris.size() > limit) {
            release.run();
            service.showError("每批请选择 1–" + limit + " 个文件，可在设置中调整");
            return false;
        }
        if (service.node == null || service.stopped || service.disconnecting) {
            release.run();
            service.showError("请先连接局域网");
            return false;
        }
        List<Uri> batch = new ArrayList<>(new LinkedHashSet<>(uris));
        SendDocumentBatch documents;
        try {
            DocumentGrants.get(service).retain(batch);
            documents = new SendDocumentBatch(service, batch, keyboardMime, release);
        } catch (IOException | SecurityException error) {
            release.run();
            service.showError(error.getMessage());
            return false;
        }
        Preparation preparation = begin(peer, "准备发送 " + batch.size() + " 个文件", batch.size(),
                batch, null, keyboardMime, restored);
        if (preparation == null) {
            release.run();
            return false;
        }
        Runnable discard = () -> {
            documents.discardUnsubmitted(preparation.submitted);
            finish(preparation);
        };
        Runnable cleanup = () -> {
            if (android.os.Looper.myLooper() == service.main.getLooper() && !captureWorker.isShutdown()) {
                captureWorker.execute(discard);
            } else discard.run();
        };
        ChatService.Throwing send = task -> {
            LanNode current = verify(preparation, task);
            int first = preparation.submitted;
            current.checkOfferCapacity(batch.size() - first);
            List<LanNode.Source> direct = documents.directSources(task, first);
            if (direct.isEmpty()) {
                List<Uri> remaining = documents.uncopied(first);
                if (!remaining.isEmpty()) {
                    service.cleanStaging();
                    preflightCopies(remaining, task);
                }
                for (Uri uri : remaining) documents.copy(uri, task, Long.MAX_VALUE);
            }
            for (int start = first; start < batch.size(); start += Protocol.MAX_ATTACHMENTS_PER_MESSAGE) {
                checkTransfer(task);
                stage(task, "等待批量确认空位");
                current.awaitSendSlot(task);
                validate(preparation);
                int end = Math.min(start + Protocol.MAX_ATTACHMENTS_PER_MESSAGE, batch.size());
                LanNode.Message reply = start == 0 ? preparation.reply : null;
                if (direct.isEmpty()) {
                    current.sendFiles(preparation.target, documents.files(start, end), Collections.emptyMap(), task, reply);
                } else {
                    current.sendSources(preparation.target, direct.subList(start - first, end - first), task, reply);
                }
                preparation.submitted = end;
                service.main.post(() -> service.clearReply(preparation.peer, preparation.reply));
            }
        };
        Runnable submit = () -> service.transferJob(send, cleanup, "", "已取消，已发邀请保留；未发文件需重新选择", true, preparation);
        if (documents.temporary.isEmpty()) submit.run();
        else documents.capture(preparation, submit, cleanup);
        return true;
    }
}
