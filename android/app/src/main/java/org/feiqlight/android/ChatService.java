package org.feiqlight.android;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.*;
import android.net.wifi.WifiManager;
import android.os.*;
import org.feiqlight.android.core.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public final class ChatService extends Service {
    private static volatile ChatService instance;
    static int phoneRemotePort() throws IOException {
        ChatService current=instance;
        if(current==null)throw new IOException("请先连接局域网，再开启手机远控");
        return PhoneRemoteAccess.portFor(current.requireNode().port());
    }
    public interface Observer { void changed(); void error(String text); default void transfersChanged() { changed(); } default void sent(String peer) { } default void preparationAdded(String peer) { } default boolean foreground(){return false;} }
    public final class LocalBinder extends Binder { ChatService service() { return ChatService.this; } }
    final Handler main=new Handler(Looper.getMainLooper());
    final ClipboardInbox clipboardInbox=new ClipboardInbox(this);
    final ClipboardSync clipboardSync=new ClipboardSync(this);
    final ShizukuClipboard shizukuClipboard=new ShizukuClipboard(this);
    final HistoryMirror historyMirror=new HistoryMirror(this);
    boolean clipboardForeground(){return observers.stream().anyMatch(Observer::foreground);}
    void clipboardSettingsChanged(){LanNode current=node;if(current!=null)current.allowClipboardPush=getSharedPreferences("settings",0).getBoolean("allow_lan_clipboard_push",false);if(current==null||!current.allowClipboardPush)clipboardInbox.clear();}
    void pushClipboard(LanNode.Peer peer,String text) {
        discovery.execute(()->{try{String result=LanClipboard.push(requireNode(),peer,text);main.post(()->android.widget.Toast.makeText(this,ClipboardInbox.resultText(result),android.widget.Toast.LENGTH_LONG).show());}
            catch(IOException error){showError("推送剪贴板未完成："+error.getMessage());}});
    }
    void connectionCode(Consumer<String> ready) {
        discovery.execute(()->{try{LanNode current=requireNode();LanNetwork route=lanNetwork;if(route==null)throw new IOException("没有可分享的物理私网地址");
            String code=PairingCode.create(getSharedPreferences("settings",0).getString("device_id",null),current.security().fingerprint,route.addresses(),current.port());main.post(()->{if(node==current)ready.accept(code);});}
            catch(IOException error){showError(error.getMessage());}});
    }
    void searchGlobal(String query,java.util.function.BooleanSupplier current,Consumer<List<ChatStore.GlobalMatch>> ready,Consumer<String> error) {
        if(stopped)return;
        archive.execute(()->{try(ChatStore reader=new ChatStore(this)){if(stopped||!current.getAsBoolean())return;List<ChatStore.GlobalMatch> rows=reader.searchGlobal(query,current);main.post(()->{if(!stopped&&current.getAsBoolean())ready.accept(rows);});}
            catch(RuntimeException failure){main.post(()->{if(current.getAsBoolean())error.accept("搜索失败："+failure.getMessage());});}});
    }
    void pairCode(String code) {
        discovery.execute(()->{try{LanNode current=requireNode();LanNode.Peer peer=PairingCode.parse(code).connect(current);main.post(()->{if(node==current){publish();android.widget.Toast.makeText(this,"已完成与 "+peer.name+" 的配对",android.widget.Toast.LENGTH_LONG).show();}});}
            catch(IOException error){showError(error.getMessage());}});
    }
    final ExecutorService io=Executors.newSingleThreadExecutor();
    private final ExecutorService discovery=Executors.newSingleThreadExecutor();
    private final ExecutorService toolTasks=Executors.newFixedThreadPool(2);
    private final ExecutorService guestTasks=Executors.newSingleThreadExecutor();
    private final ExecutorService guestCleanup=Executors.newSingleThreadExecutor();
    final ExecutorService archive=Executors.newSingleThreadExecutor();
    private final AtomicBoolean refreshQueued=new AtomicBoolean(),refreshAgain=new AtomicBoolean(),publishQueued=new AtomicBoolean();
    private final ExecutorService transferWorker=Executors.newSingleThreadExecutor();
    private final ExecutorService receiveWorker=Executors.newFixedThreadPool(6);
    private final ExecutorService retries=Executors.newSingleThreadExecutor();
    private final ExecutorService textRetries=Executors.newSingleThreadExecutor();
    private final Set<String> retrying=ConcurrentHashMap.newKeySet();
    private final AtomicBoolean busy=new AtomicBoolean();
    // 接收、转发读取与本机删除只互斥同一文件；删除不占用整个传输通道。
    final Set<File> receivedFileOperations=ConcurrentHashMap.newKeySet();
    static final class QueuedTransfer {
        final Runnable start,cleanup;
        final SendPreparationQueue.Preparation preparation;
        QueuedTransfer(Runnable start,Runnable cleanup){this(start,cleanup,null);}
        QueuedTransfer(Runnable start,Runnable cleanup,SendPreparationQueue.Preparation preparation){this.start=start;this.cleanup=cleanup;this.preparation=preparation;}
    }
    private final ArrayDeque<QueuedTransfer> queuedTransfers=new ArrayDeque<>();
    private final SendPreparationQueue preparations=new SendPreparationQueue(this,queuedTransfers);
    int queuedTransfers(){return queuedTransfers.size();}
    void cancelQueuedTransfers(){preparations.cancelQueued();changed();}
    List<SendPreparationQueue.Preparation> preparing(String peer){return preparations.forPeer(peer);}
    void cancelPreparation(String id){preparations.cancel(id);}
    void preparationAdded(String peer){for(Observer observer:new ArrayList<>(observers))observer.preparationAdded(peer);changed();}
    private final Set<Observer> observers=new HashSet<>();
    private final LocalBinder binder=new LocalBinder();
    ChatStore store;
    ReceivedStorage storage;
    private final LinkedHashMap<String,ReceiveRequest> waiting=new LinkedHashMap<>();
    private final ReceiveScheduler receives=new ReceiveScheduler(this,waiting);
    private final java.util.concurrent.atomic.AtomicLong networkRecoveryEpoch=new java.util.concurrent.atomic.AtomicLong();
    private final Map<String,Long> peerOnlineGeneration=new HashMap<>();
    private Set<String> lastOnlinePeers=new HashSet<>();
    private static final class AutoRetryAttempt {
        final String token; int count; long next;
        AutoRetryAttempt(String token){this.token=token;}
    }
    private final LinkedHashMap<String,AutoRetryAttempt> autoRetriedReceives=new LinkedHashMap<>(),autoRetriedSends=new LinkedHashMap<>();
    private final AtomicBoolean autoRetryQueued=new AtomicBoolean(),autoRetryAgain=new AtomicBoolean(),autoRetryDelayed=new AtomicBoolean();
    private final Runnable delayedAutoRetry=()->{autoRetryDelayed.set(false);scheduleAutoRetry();};
    private boolean autoRetryEnabled;
    final LinkedHashMap<String,Boolean> canceledIncomingOffers=new LinkedHashMap<>();
    boolean incomingOfferCanceled(String peer,long packet) {
        synchronized(canceledIncomingOffers){return canceledIncomingOffers.containsKey(peer+":"+packet);}
    }
    boolean incomingOfferCanceled(String peer,long packet,long file) {
        synchronized(canceledIncomingOffers){return canceledIncomingOffers.containsKey(peer+":"+packet)||canceledIncomingOffers.containsKey(peer+":"+packet+":"+file);}
    }
    static int concurrentReceiveLimit(SharedPreferences prefs) { int value=prefs.getInt("concurrent_receive_limit",3);return value>=1&&value<=6?value:3; }
    int concurrentReceiveLimit(){return concurrentReceiveLimit(getSharedPreferences("settings",MODE_PRIVATE));}
    long receiveEpoch(){return connectionEpoch;}
    boolean receiveCurrent(long epoch){return currentConnection(epoch)&&!disconnecting;}
    volatile boolean disconnecting;
    static final class ReceiveRequest {
        final LanNode.Peer peer; final long packet; final Protocol.Attachment file;
        volatile boolean offerCanceled, rejected, rejectWholeOffer, connectionInterrupted;
        boolean autoRetry;
        Runnable afterReject;
        volatile LanNode.Transfer task;
        ReceiveRequest(LanNode.Peer peer,long packet,Protocol.Attachment file) { this.peer=peer; this.packet=packet; this.file=file; }
    }
    volatile LanNode node;
    private volatile LanNode startingNode;
    private volatile LanNetwork lanNetwork;
    private final List<ToolsGateway> gateways=new java.util.concurrent.CopyOnWriteArrayList<>();
    static Intent toolIntent(Context context,Uri url,String peerId,String mode,boolean phone) {
        if("share".equals(mode)) {
            return new Intent(Intent.ACTION_VIEW,url).addCategory(Intent.CATEGORY_BROWSABLE).putExtra("peer_id",peerId).putExtra("tool_mode",mode);
        }
        return new Intent(context,RemoteActivity.class).setData(url).putExtra("phone",phone).putExtra("peer_id",peerId).putExtra("tool_mode",mode);
    }
    void enableClipboardSync(LanNode.Peer peer,Runnable ready,Consumer<String> failed) {
        if(stopped)return;
        LanNode current=node;long epoch=connectionEpoch;int transport=current==null?0:current.transportEpoch();
        toolTasks.execute(()->{try {
            if(!currentConnection(epoch))return;
            if(current==null)throw new IOException("请先连接局域网");
            if(!current.isPeerTrusted(peer))current.verifyPeer(peer);
            main.post(()->{
                if(!currentConnection(epoch)||node!=current||transport!=current.transportEpoch()){failed.accept("连接已变化，请重试");return;}
                try {clipboardSync.setEnabled(peer,true);ready.run();}
                catch(IOException error){failed.accept(error.getMessage());}
            });
        }catch(Exception error){main.post(()->failed.accept(error.getMessage()==null?"配对验证未完成":error.getMessage()));}});
    }
    void openTool(LanNode.Peer peer,int port,String mode,boolean phone,Consumer<Intent> ready) {
        if(stopped)return;
        LanNode current=node;LanNetwork route=lanNetwork;long epoch=connectionEpoch;int transport=current==null?0:current.transportEpoch();
        toolTasks.execute(()->{try {
            if(current==null||route==null)throw new IOException("请先连接局域网");current.verifyPeer(peer);
            ToolsGateway gateway;
            synchronized(gateways){
                if(!currentConnection(epoch)||node!=current||transport!=current.transportEpoch()||disconnecting)return;
                gateways.removeIf(ToolsGateway::isClosed);
                ToolsGateway existing=gateways.stream().filter(value->value.matches(peer,port)).findFirst().orElse(null);
                if(existing==null&&gateways.size()>=8)throw new IOException("已打开 8 个设备工具入口，请等待空闲入口回收后重试");
                gateway=existing==null?new ToolsGateway(current.security(),peer,port,route,current):existing;
                if(existing==null)gateways.add(gateway);
            }
            main.post(()->{if(!currentConnection(epoch)||node!=current||transport!=current.transportEpoch()){synchronized(gateways){gateways.remove(gateway);}gateway.close();return;}
                ready.accept(toolIntent(this,Uri.parse(gateway.url()+"#"+mode),peer.id(),mode,phone));});
        }catch(Exception error){fail(error);}});
    }
    List<String> localAddresses()throws IOException {
        LanNetwork route=lanNetwork;
        return (route!=null?route:networkFactory.apply(getSystemService(ConnectivityManager.class))).addresses();
    }
    void forgetSecurity(LanNode.Peer peer){
        queue(()->{
            try{
                String revoked=requireNode().forgetSecurity(peer);
                if(revoked!=null)new ToolsPairings(this).forgetFingerprint(revoked);
                main.post(()->{
                    preparations.cancelPeer(peer.id());
                    synchronized(gateways){gateways.removeIf(ToolsGateway::isClosed);}
                });
                showError("已撤销设备信任，下次连接需重新核对");
            }
            catch(Exception e){
                fail(e);
            }
        });
    }
    // 只移除本次快照中的实例，避免网络线程清空刚由 UI 加入的新网关。
    private void closeGateways(){List<ToolsGateway> closing;synchronized(gateways){closing=new ArrayList<>(gateways);gateways.clear();}for(ToolsGateway gateway:closing)gateway.close();}
    volatile SecureIdentity.Confirmation securityConfirmation;
    private SharedFiles sharedFiles;
    private volatile GuestTransfer guestTransfer;
    private volatile long guestEpoch;
    private volatile LanNode.Transfer guestPreparation;
    interface GuestFactory {GuestTransfer create(List<LanNode.Source> sources,Map<String,String> relatives,boolean upload,LanNetwork route,boolean text)throws IOException;}
    GuestFactory guestFactory=(sources,relatives,upload,route,text)->new GuestTransfer(this,sources,relatives,upload,false,route,text);
    GuestTransfer guestTransfer(){return guestTransfer;}
    void stopGuest(){
        guestEpoch++;LanNode.Transfer task=guestPreparation;guestPreparation=null;if(task!=null)task.close();
        GuestTransfer previous=guestTransfer;guestTransfer=null;
        if(previous!=null){previous.requestStop();guestCleanup.execute(()->{previous.close();if(!previous.cleanupError.isEmpty())showError(previous.cleanupError);});}
    }
    void startGuest(List<Uri> files,boolean upload,Consumer<Boolean> done) {
        startGuest(files,upload,false,done);
    }
    void startGuest(List<Uri> files,boolean upload,boolean text,Consumer<Boolean> done) {
        if(!online()){showError("请先连接局域网");done.accept(false);return;}
        stopGuest();long epoch=guestEpoch;LanNetwork route=lanNetwork;LanNode current=node;int transport=current.transportEpoch();
        LanNode.Transfer task=new LanNode.Transfer();guestPreparation=task;
        guestTasks.execute(()->{try {
            List<LanNode.Source> sources=new ArrayList<>();Map<String,String> relatives=new HashMap<>();Set<String> selected=new HashSet<>();
            for(Uri uri:files){
                checkTransfer(task);
                if(android.provider.DocumentsContract.isTreeUri(uri)&&!android.provider.DocumentsContract.isDocumentUri(this,uri)){
                    for(SendFiles.Entry entry:SendFiles.folder(this,uri,StoreZipWriter.MAX_ENTRIES-sources.size(),task))if(selected.add(entry.uri.toString())){
                        sources.add(new DocumentSource(this,entry.uri,uri));
                        relatives.put(entry.uri.toString(),entry.relative);
                        if(sources.size()>StoreZipWriter.MAX_ENTRIES)throw new IOException("单次最多 "+StoreZipWriter.MAX_ENTRIES+" 个文件");
                    }
                }else if(selected.add(uri.toString()))sources.add(new DocumentSource(this,uri));
                if(sources.size()>StoreZipWriter.MAX_ENTRIES)throw new IOException("单次最多 "+StoreZipWriter.MAX_ENTRIES+" 个文件");
            }
            checkTransfer(task);
            GuestTransfer created=guestFactory.create(sources,relatives,upload,route,text);created.received=()->main.post(this::changed);created.warning=this::showError;
            if(stopped||task.isCancelled()||epoch!=guestEpoch||node!=current||transport!=current.transportEpoch()){created.close();main.post(()->done.accept(false));return;}
            main.post(()->{if(stopped||epoch!=guestEpoch||!online()||node!=current||transport!=current.transportEpoch()){
                created.requestStop();if(guestCleanup.isShutdown())created.closeAsync();else guestCleanup.execute(created::close);done.accept(false);return;
            }guestTransfer=created;done.accept(true);});
        }catch(Exception e){if(!task.isCancelled()&&!stopped)fail(e);main.post(()->done.accept(false));}
        finally{if(guestPreparation==task)guestPreparation=null;task.close();}});
    }
    interface SharedFactory { SharedFiles create(List<Uri> tree,int port)throws IOException; }
    SharedFactory sharedFactory=(tree,port)->new SharedFiles(this,tree,port,false,lanNetwork);
    private long sharingEpoch;
    private int connectedPort;
    volatile boolean stopped;
    private volatile boolean connecting;
    private final Object connectionLock=new Object();
    private volatile long connectionEpoch;
    // 工厂不接受外部 Intent 参数；回归测试可替换为真实回环节点，避免接触用户局域网。
    java.util.function.BiFunction<SharedPreferences,LanNode.Listener,LanNode> connectionFactory=(prefs,listener)->new LanNode(prefs.getInt("port",2425),false,
        prefs.getString("login",""),"Android",prefs.getString("name",Build.MODEL),prefs.getString("group","我的局域网"),listener);
    java.util.function.Function<ConnectivityManager,LanNetwork> networkFactory=LanNetwork::new;
    private volatile String activePeer="";
    private final Map<String,LanNode.Message> replyTargets=new ConcurrentHashMap<>();
    LanNode.Message replyTarget(String peer){return replyTargets.get(peer);}
    void setReply(String peer,LanNode.Message message){if(message==null)replyTargets.remove(peer);else replyTargets.put(peer,message.copy());changed();}
    void clearReply(String peer,LanNode.Message expected){if(expected!=null)replyTargets.remove(peer,expected);}
    void findMessage(String peer,long packet,boolean outgoing,Consumer<LanNode.Message> done) {
        queue(()->{LanNode.Message message=store.findMessage(peer,packet,outgoing);main.post(()->done.accept(message));});
    }
    volatile LanNode.Transfer transfer;
    final Map<String,ReceiveRequest> activeReceives=new ConcurrentHashMap<>();
    private volatile Runnable transferCleanup;
    final java.util.concurrent.atomic.AtomicLong transferEpoch=new java.util.concurrent.atomic.AtomicLong();
    Diagnostics diagnostics;
    private WifiManager.MulticastLock multicast;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock cpuLock;
    private ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback callback;
    private BroadcastReceiver tetherReceiver;
    private List<ChatStore.Conversation> conversations=new ArrayList<>();
    private String status="未连接";
    String transferStatus="";
    private volatile String transferOutcome="";
    static final class FileProgress {
        final int percent; final String state; final LanNode.Transfer task;
        Uri openUri;
        final double bytesPerSecond;
        final boolean live;
        FileProgress(int percent,String state,LanNode.Transfer task) {this(percent,state,0,task,false);}
        FileProgress(int percent,String state,double bytesPerSecond,LanNode.Transfer task) {this(percent,state,bytesPerSecond,task,true);}
        private FileProgress(int percent,String state,double bytesPerSecond,LanNode.Transfer task,boolean live) {
            this.percent=percent;
            this.state=state;
            this.bytesPerSecond=bytesPerSecond;
            this.task=task;
            this.live=live;
        }
    }
    final LinkedHashMap<String,FileProgress> fileProgress=new LinkedHashMap<>();
    private final Map<String,FileProgress> replayProgress=new HashMap<>();
    private final Map<String,Boolean> outgoingExists=Collections.synchronizedMap(new LinkedHashMap<String,Boolean>(128,.75f,true){
        @Override protected boolean removeEldestEntry(Map.Entry<String,Boolean> entry){return size()>LanNode.MAX_FILE_LIMIT;}
    });
    private final Map<String,java.util.concurrent.atomic.AtomicReference<Runnable>> outgoingSamples=new HashMap<>();
    private void outgoingProgress(LanNode.Peer peer,long packet,long file,int percent,String state,double speed,long epoch) {
        String key=fileKey(peer.id(),packet,file,true);
        Runnable deliver=()->{
            if(!currentConnection(epoch))return;
            Boolean present=outgoingExists.get(key);
            if(present==null){LanNode.Message message=store.findMessage(peer.id(),packet,true);present=message!=null&&message.files.stream().anyMatch(item->item.id==file);outgoingExists.put(key,present);}
            if(present)main.post(()->{if(currentConnection(epoch)&&Boolean.TRUE.equals(outgoingExists.get(key)))fileProgress(peer.id(),packet,file,true,percent,state,speed,null);});
        };
        synchronized(outgoingSamples) {
            if(!TransferStage.movingBytes(state)){outgoingSamples.remove(key);queue(deliver);return;}
            java.util.concurrent.atomic.AtomicReference<Runnable> previous=outgoingSamples.get(key);
            if(previous!=null){previous.set(deliver);return;}
            java.util.concurrent.atomic.AtomicReference<Runnable> sample=new java.util.concurrent.atomic.AtomicReference<>(deliver);outgoingSamples.put(key,sample);
            queue(()->{synchronized(outgoingSamples){outgoingSamples.remove(key,sample);}sample.get().run();});
        }
    }
    private boolean transferNotificationQueued;
    final Runnable notifyTransfers=()->{transferNotificationQueued=false;for(Observer observer:new ArrayList<>(observers))observer.transfersChanged();};
    static String fileKey(String peer,long packet,long file,boolean outgoing) {return peer+"/"+packet+"/"+file+"/"+outgoing;}
    // 曾保存后又删除本机文件、正在重新接收的附件；持久化后重启、暂停续传期间邀请失效也能恢复删除态。
    final Set<String> receivedBefore=java.util.concurrent.ConcurrentHashMap.newKeySet();
    void rememberReceivedBefore(String key,boolean value) {
        if(!(value?receivedBefore.add(key):receivedBefore.remove(key)))return;
        SharedPreferences.Editor editor=getSharedPreferences("received_before",MODE_PRIVATE).edit();
        if(value)editor.putBoolean(key,true);else editor.remove(key);
        editor.apply();
    }
    static boolean wasStored(String state) {return "已保存".equals(state)||"本机文件已删除".equals(state)||state!=null&&state.startsWith("已接收");}
    FileProgress progress(String peer,long packet,long file,boolean outgoing) {
        String key=fileKey(peer,packet,file,outgoing); FileProgress replay=replayProgress.get(key);
        return replay!=null?replay:fileProgress.get(key);
    }
    void fileProgress(String peer,long packet,long file,boolean outgoing,int percent,String state,LanNode.Transfer task) {
        fileProgress(peer,packet,file,outgoing,percent,state,0,task);
    }
    void fileProgress(String peer,long packet,long file,boolean outgoing,int percent,String state,double bytesPerSecond,LanNode.Transfer task) {
        String key=fileKey(peer,packet,file,outgoing);
        FileProgress previous=fileProgress.get(key);
        if(outgoing&&previous!=null&&"对方已校验保存".equals(previous.state)&&!"对方已校验保存".equals(state)&&!TransferStage.replay(state)&&!TransferStage.REPLAY_INTERRUPTED.equals(state))return;
        if(!outgoing&&previous!=null&&(previous.state.equals("对方已取消发送")||previous.state.equals("已拒绝"))&&!state.equals(previous.state)&&!state.equals("已保存")
            &&!state.startsWith("已接收")&&!state.equals("本机文件已删除"))return;
        FileProgress next=new FileProgress(Math.max(0,Math.min(100,percent)),state,bytesPerSecond,task);
        if(outgoing&&TransferStage.REPLAY_INTERRUPTED.equals(state))replayProgress.remove(key);
        else if(outgoing&&TransferStage.replay(state))replayProgress.put(key,next);
        else {
            replayProgress.remove(key);
            fileProgress.remove(key);fileProgress.put(key,next);
            if(previous==null||!previous.state.equals(state)||previous.percent/10!=percent/10)queue(()->store.transfer(key,peer,packet,percent,state));
            while(fileProgress.size()>2000)fileProgress.remove(fileProgress.keySet().iterator().next());
        }
        // 限频而非反复延后：连续的大文件进度也必须在传输途中画出来。
        if(!transferNotificationQueued){transferNotificationQueued=true;main.postDelayed(notifyTransfers,60);}
    }
    void cancelFile(String peer,long packet,long file) { receives.cancelFile(peer,packet,file); }
    void pauseFile(String peer,long packet,long file) { receives.pauseFile(peer,packet,file); }
    void pauseAllReceives() { receives.pauseAllReceives(); }
    void pauseReceives(List<ChatStore.FileTask> items) { receives.pauseReceives(items); }
    void fileTasks(Consumer<List<ChatStore.FileTask>> result) {
        // 主线程保存进度对象身份；后台慢查询回来时以期间新发布的保存/删除结果为准。
        Map<String,FileProgress> progressBefore=new HashMap<>(fileProgress);
        if(stopped)return;
        archive.execute(()->{try{List<ChatStore.FileTask> rows;
            try(ChatStore reader=new ChatStore(this)){if(stopped)return;rows=reader.fileTasks();}
            for(ChatStore.FileTask task:rows)if(!task.message.outgoing) {
                File local=receivedFile(task.peer,task.message.number,task.file);
                task.openUri=storage.readableUri(local,task.file.name);task.stored=task.openUri!=null;task.unavailable=!task.stored&&storage.saved(local)!=null;
            }
            SharedPreferences guests=getSharedPreferences("guest_received",MODE_PRIVATE);
            for(Map.Entry<String,?> entry:guests.getAll().entrySet()) {
                if(!entry.getKey().matches("[a-f0-9]{64}")||!(entry.getValue() instanceof String))continue;
                File local=new File(new File(getFilesDir(),"received"),entry.getKey());
                long size=local.length(),time=local.lastModified();String relative=null,metadata=guests.getString("meta:"+entry.getKey(),"");
                if(!metadata.isEmpty())try {
                    org.json.JSONObject meta=new org.json.JSONObject(metadata);
                    size=Math.max(0,meta.optLong("size",size));
                    time=Math.max(0,meta.optLong("time",time));
                    String path=meta.optString("relativePath","");
                    if(Protocol.safeRelativePath(path)&&path.endsWith("/"+entry.getValue()))relative=path;
                }
                catch(org.json.JSONException e){showError("访客接收记录损坏，已使用本机文件信息："+entry.getValue());}
                Protocol.Attachment file=new Protocol.Attachment(0,(String)entry.getValue(),size,0);
                file.relativePath=relative;
                LanNode.Message message=new LanNode.Message();
                message.number=Long.parseLong(entry.getKey().substring(0,15),16);
                message.outgoing=false;
                message.time=time;
                message.files=Collections.singletonList(file);
                message.text="[文件] "+file.name;
                message.state="已保存";
                ChatStore.FileTask task=new ChatStore.FileTask("browser-guests",message,file);
                task.guestFile=local;
                task.openUri=storage.readableUri(local,file.name);task.stored=task.openUri!=null;
                task.unavailable=!task.stored&&storage.saved(local)!=null;
                rows.add(task);
            }
            rows.sort(Comparator.comparingLong((ChatStore.FileTask task)->task.message.time).reversed().thenComparing(Comparator.comparingLong((ChatStore.FileTask task)
                ->task.message.number).reversed()).thenComparing(task->task.peer));
            main.post(()->{if(stopped)return;
                for(ChatStore.FileTask task:rows)if(task.guestFile==null&&!task.message.outgoing) {
                    FileProgress previous=progress(task.peer,task.message.number,task.file.id,false);
                    String key=fileKey(task.peer,task.message.number,task.file.id,false);
                    if(previous!=progressBefore.get(key)&&previous!=null&&wasStored(previous.state)) {
                        task.stored=!previous.state.equals("本机文件已删除");
                        task.unavailable=false;
                        task.savedProgress=new ChatStore.TransferState(key,previous.percent,previous.state);
                        continue;
                    }
                    if(task.unavailable)continue;
                    String previousState=previous!=null?previous.state:task.savedProgress!=null?task.savedProgress.state:task.message.state;
                    if(task.stored) {
                        if("本机文件已删除".equals(previousState)) {
                            task.savedProgress=new ChatStore.TransferState(key,100,"已保存");
                            fileProgress(task.peer,task.message.number,task.file.id,false,100,"已保存",null);
                        }
                        continue;
                    }
                    if(wasStored(previousState)&&!"本机文件已删除".equals(previousState)) {
                        task.savedProgress=new ChatStore.TransferState(key,0,"本机文件已删除");
                        fileProgress(task.peer,task.message.number,task.file.id,false,0,"本机文件已删除",null);
                    }
                }
                result.accept(rows);
            });}catch(RuntimeException error){if(!stopped)fail(error);}});
    }
    boolean offering(String peer,long packet,long file) {LanNode current=node;return current!=null&&current.offering(peer,packet,file);}
    boolean canCancelOutgoing(String peer,long packet) {LanNode current=node;return current!=null&&current.canCancelOutgoing(peer,packet);}
    boolean canCancelOutgoingFile(String peer,long packet,int fileId) {LanNode current=node;return current!=null&&current.canCancelOutgoingFile(peer,packet,fileId);}
    void cancelOutgoingFile(String peer,LanNode.Message message,int fileId,Consumer<Boolean> done) {
        queue(()->{try {
            LanNode current=requireNode();boolean canceled=current.cancelOutgoingFile(peer,message.number,fileId,message.state,true);
            if(!canceled)showError("此文件已完成或已取消");
            publish();main.post(()->{if(!stopped)done.accept(canceled);});
        }catch(Exception error){fail(error);main.post(()->{if(!stopped)done.accept(false);});}});
    }
    boolean hasUndeliveredOutgoing(String peer,LanNode.Message message) {
        if(message==null)return false;
        LanNode current=node;
        return current==null?message.outgoing&&!message.files.isEmpty()&&LanNode.isUnconfirmedState(message.state):current.hasUndeliveredOutgoing(peer,message.number,message.state);
    }
    void cancelOutgoing(String peer,LanNode.Message message,Consumer<Boolean> done) {
        queue(()->{
            try {
                LanNode current=node;
                if(current==null){showError("请先连接局域网");main.post(()->{if(!stopped)done.accept(false);});return;}
                boolean canceled=current.cancelOutgoing(peer,message.number,message.state,true);
                if(canceled) {
                    LanNode.Message stored=store.findMessage(peer,message.number,true);
                    if(stored!=null&&!("已送达".equals(stored.state)||"已取消发送".equals(stored.state))){
                        stored.state="已取消发送";
                        LanNode.Peer target=store.conversations().stream().filter(item->item.peer.id().equals(peer)).map(item->item.peer).findFirst().orElse(null);
                        if(target!=null)store.message(target,stored,true,peer.equals(activePeer));
                    }
                    publish();main.post(()->{if(!stopped)done.accept(true);});
                } else {showError("此消息已发送完成或已结束，无需取消");main.post(()->{if(!stopped)done.accept(false);});}
            } catch(Exception error){fail(error);main.post(()->{if(!stopped)done.accept(false);});}
        });
    }
    private boolean notificationQueued;
    private boolean networkReady;
    private final Runnable notifyChanges=()->{notificationQueued=false;for (Observer observer:new ArrayList<>(observers)) observer.changed();};
    @Override public void onCreate() {
        super.onCreate();
        store=new ChatStore(this);
        store.historyChanged=historyMirror::changed;
        historyMirror.resume();
        storage=new ReceivedStorage(this);
        autoRetryEnabled=storage.autoRetry();
        diagnostics=new Diagnostics(this);
        receivedBefore.addAll(getSharedPreferences("received_before",MODE_PRIVATE).getAll().keySet());
        instance=this;
        clipboardSync.start();
        shizukuClipboard.start();
        NotificationManager manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("connection","局域网连接",NotificationManager.IMPORTANCE_LOW));
        manager.createNotificationChannel(new NotificationChannel("messages","新消息",NotificationManager.IMPORTANCE_DEFAULT));
        io.execute(()->{
            try {
                store.recoverPending();
                synchronized(canceledIncomingOffers){for(String key:store.incomingCancellations())canceledIncomingOffers.put(key,true);}
                List<ChatStore.TransferState> saved=store.transfers(null,2000);
                main.post(()->{
                    for(ChatStore.TransferState item:saved)fileProgress.putIfAbsent(item.key,new FileProgress(item.percent,item.state,null));
                });
                directory("offers");cleanReceivedPartials();
                publish();
            }
            catch (Exception e) {
                fail(e);
            }
        });
    }
    @Override public IBinder onBind(Intent intent) { return binder; }
    static boolean shouldRestoreConnection(Context context) {
        SharedPreferences prefs=context.getSharedPreferences("settings",MODE_PRIVATE);
        // 旧版在首次连接时生成 login；新安装没有此标记，不擅自加入局域网。
        return prefs.getBoolean("auto_connect",true) && prefs.getBoolean("connection_enabled",prefs.contains("login"));
    }
    boolean connectionActive() { return node!=null || connecting || disconnecting; }
    boolean canDisconnect() { return node!=null || connecting; }
    @Override public int onStartCommand(Intent intent,int flags,int startId) {
        if (intent!=null && "stop".equals(intent.getAction())) { disconnect(); return START_NOT_STICKY; }
        boolean keepBackground=getSharedPreferences("settings",MODE_PRIVATE).getBoolean("keep_background",true)||clipboardSync.anyEnabled();
        if(node!=null || connecting) return keepBackground?START_STICKY:START_NOT_STICKY;
        if(intent==null&&(!keepBackground||!getSharedPreferences("settings",MODE_PRIVATE).getBoolean("connection_enabled",false))){stopSelf(startId);return START_NOT_STICKY;}
        if(stopped || (intent!=null && "restore".equals(intent.getAction()) && !shouldRestoreConnection(this))) { stopSelf(startId); return START_NOT_STICKY; }
        // 系统回收后可恢复用户仍开启的连接；手动断开后不能被粘性服务重新拉起。
        try { startForeground(1,notification("connection","局域网连接","正在连接…",true)); connect(); }
        catch (RuntimeException e) { fail(e); stopSelf();return START_NOT_STICKY; }
        return keepBackground?START_STICKY:START_NOT_STICKY;
    }
    private Notification notification(String channel,String title,String text,boolean ongoing) {
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b=new Notification.Builder(this,
            channel).setSmallIcon(R.drawable.ic_notify).setContentTitle(title).setContentText(text).setContentIntent(open).setOngoing(ongoing).setAutoCancel(!ongoing)
            .setVisibility(Notification.VISIBILITY_PRIVATE);
        if (ongoing) b.addAction(new Notification.Action.Builder(null,"断开",PendingIntent.getService(this,1,new Intent(this,ChatService.class).setAction("stop"),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT)).build());
        return b.build();
    }
    private void connect() {
        synchronized(connectionLock) {
            if(stopped || node!=null || connecting) return;
            diagnostics.record(Diagnostics.Event.Connecting);networkReady=false;
            long epoch=++connectionEpoch; disconnecting=false; connecting=true; status="正在连接…";
            io.execute(()->connectInBackground(epoch));
        }
        changed();
    }
    private boolean currentConnection(long epoch) { return !stopped && epoch==connectionEpoch; }
    private void connectInBackground(long epoch) {
            if(!currentConnection(epoch)) return;
            LanNode next=null;
            try {
                SharedPreferences prefs=getSharedPreferences("settings",MODE_PRIVATE);
                if(!prefs.contains("connection_enabled")) prefs.edit().putBoolean("connection_enabled",prefs.contains("login")).apply();
                String login=prefs.getString("login",null); if(login==null) { login="android-"+UUID.randomUUID().toString().substring(0,8); prefs.edit().putString("login",login).apply(); }
                String deviceId=Protocol.normalizeDeviceId(prefs.getString("device_id",null));
                if(deviceId==null) { deviceId=UUID.randomUUID().toString().replace("-","");if(!prefs.edit().putString("device_id",deviceId).commit())throw new IOException("无法保存本机身份"); }
                next=connectionFactory.apply(prefs,new LanNode.Listener() {
                    @Override public void peersChanged() { if(currentConnection(epoch)) requestPublish(); }
                    @Override public void error(String text) { if(currentConnection(epoch)) showError(text); }
                    @Override public void networkStateChanged(boolean available,String reason) {
                        main.post(()->{if(currentConnection(epoch))updateNetworkStatus(available,reason);});
                    }
                    @Override public void networkReset(){
                        networkRecoveryEpoch.incrementAndGet();
                        if(currentConnection(epoch)){
                            GuestTransfer guest=guestTransfer;if(guest!=null)guest.requestStop();
                            closeGateways();PhoneRemoteService.stopActive();
                        }
                        main.post(()->{
                            if(currentConnection(epoch)){
                                replayProgress.clear();
                                shizukuClipboard.suspend();
                                receives.networkReset();
                                cancelQueuedTransfers();
                                preparations.cancelActive();
                                stopGuest();
                                closeSharing();
                            }
                        });
                    }
                    @Override public void message(LanNode.Peer peer,LanNode.Message message,boolean update) { if(currentConnection(epoch)||update) incoming(peer,message,update,epoch); }
                    @Override public void fileProgress(LanNode.Peer peer,long packet,long file,int percent,String state,double bytesPerSecond) {
                        outgoingProgress(peer,packet,file,percent,state,bytesPerSecond,epoch);
                    }
                    @Override public void offerCanceled(LanNode.Peer peer,long packet) { if(currentConnection(epoch))ChatService.this.offerCanceled(peer,packet); }
                    @Override public void offerFileCanceled(LanNode.Peer peer,long packet,int fileId) { if(currentConnection(epoch))receives.offerCanceled(peer,packet,fileId); }
                });
                next.setDeviceId(deviceId);
                applyProfile(next,prefs);
                next.allowClipboardPush=prefs.getBoolean("allow_lan_clipboard_push",false);next.clipboardReceiver=clipboardInbox;
                next.clipboardSyncAllowed=clipboardSync::enabled;
                next.setSourceResolver(key->new DocumentSource(this,Uri.parse(key)));
                next.configureSecurity(new File(getFilesDir(),"security"),AppIdentity.get(this),(name,code)->securityConfirmation!=null&&securityConfirmation.confirm(name,code));
                cleanStaging(next);
                Map<String,String> savedStates=new HashMap<>();for(ChatStore.TransferState state:store.transfers())savedStates.put(state.key,state.state);next.restoreOutgoingStates(savedStates);
                next.replayCompletedOutgoingStates();
                next.rememberPeers(store.conversations().stream().map(c->c.peer).collect(java.util.stream.Collectors.toList()));
                next.rememberEndpoints(store.conversations().stream().map(c->c.peer.endpoint).collect(java.util.stream.Collectors.toList()));
                final LanNetwork route=networkFactory.apply(getSystemService(ConnectivityManager.class));
                next.setSocketBinding(route);
                // 先登记再复核请求，断开/销毁才能释放 start() 尚未返回的监听。
                startingNode=next;
                if(!currentConnection(epoch)) { next.close(); return; }
                next.start();
                // 节点只在成功启动且仍属于本次请求时发布；销毁/断开不能漏掉尚未发布的节点。
                synchronized(connectionLock) {
                    if(currentConnection(epoch)){node=next;lanNetwork=route;}
                    if(startingNode==next)startingNode=null;
                }
                if(node!=next) { next.close(); return; }
                final LanNode connected=next;
                main.post(()->{
                    if (!currentConnection(epoch) || node!=connected) return;
                    prefs.edit().putBoolean("connection_enabled",true).apply();
                    try {
                        WifiManager wifi=(WifiManager)getApplicationContext().getSystemService(WIFI_SERVICE);
                        if (wifi!=null) { multicast=wifi.createMulticastLock("FeiqLight"); multicast.setReferenceCounted(false); multicast.acquire(); }
                        backgroundSettingsChanged();
                        connectivity=getSystemService(ConnectivityManager.class);
                        callback=new ConnectivityManager.NetworkCallback() {
                            private void update(Network network,boolean lost) {
                                synchronized(connectionLock) {
                                    if(!currentConnection(epoch)||node!=connected)return;
                                    if(lost)route.lost(network);else route.track(network);
                                    connected.networkChanged();
                                }
                            }
                            @Override public void onAvailable(Network network) { diagnostics.record(Diagnostics.Event.NetworkChanged);update(network,false); }
                            @Override public void onLost(Network network) { update(network,true); }
                            @Override public void onLinkPropertiesChanged(Network network,LinkProperties properties) { update(network,false); }
                            @Override public void onCapabilitiesChanged(Network network,NetworkCapabilities capabilities) { update(network,false); }
                            @Override public void onBlockedStatusChanged(Network network,boolean blocked) { update(network,false); }
                        };
                        connectivity.registerNetworkCallback(new NetworkRequest.Builder()
                            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                            .addTransportType(NetworkCapabilities.TRANSPORT_VPN).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(),callback);
                        IntentFilter tetherFilter=new IntentFilter();
                        tetherFilter.addAction("android.net.wifi.WIFI_AP_STATE_CHANGED");
                        tetherFilter.addAction("android.net.conn.TETHER_STATE_CHANGED");
                        tetherReceiver=new BroadcastReceiver() {
                            @Override public void onReceive(Context context,Intent intent) {
                                if(currentConnection(epoch)&&node==connected)connected.networkChanged();
                            }
                        };
                        if(Build.VERSION.SDK_INT>=33) registerReceiver(tetherReceiver,tetherFilter,Context.RECEIVER_EXPORTED);
                        else registerReceiver(tetherReceiver,tetherFilter);
                    } catch (RuntimeException e) { showError("自动发现可能受限，可尝试手动 IP："+e.getMessage()); }
                    // 建连期间设置仍可保存；发布节点时补上最新资料，端口则以实际监听值为准。
                    applyProfile(connected,prefs);
                    connecting=false;
                    connectedPort=connected.port();
                    updateNetworkStatus(connected.networkAvailable(),connected.networkStatus());
                    connected.networkChanged();
                    // 已在线的旧客户端不一定再产生上线边沿；节点发布后恢复保存的自动重试意愿。
                    scheduleAutoRetry();
                });
                try { publish(); } catch(Exception e) { fail(e); }
            } catch (Exception e) {
                if(next!=null) next.close();
                synchronized(connectionLock) { if(node==next) node=null; }
                main.post(()->{ if(!currentConnection(epoch)) return; connecting=false; status="连接失败"; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); changed(); fail(e); });
            } finally {
                synchronized(connectionLock) { if(startingNode==next)startingNode=null; }
            }
    }
    void incoming(LanNode.Peer peer,LanNode.Message message,boolean update) {
        incoming(peer,message,update,connectionEpoch);
    }
    private void incoming(LanNode.Peer peer,LanNode.Message message,boolean update,long epoch) {
        queue(()->{
            if(!message.outgoing&&message.replyPacket>0){LanNode.Message original=store.findMessage(peer.id(),message.replyPacket,message.replyOutgoing);message.replySender=original==null?(message.replyOutgoing?getSharedPreferences("settings",0).getString("name",Build.MODEL):peer.name):message.replyOutgoing?getSharedPreferences("settings",0).getString("name",Build.MODEL):peer.name;message.replyPreview=original==null?"原消息未在本机历史中":replySummary(original);}
            boolean inserted=store.message(peer,message,update,peer.id().equals(activePeer));
            if(inserted&&message.outgoing)for(Protocol.Attachment file:message.files)outgoingExists.put(fileKey(peer.id(),message.number,file.id,true),true);
            if(inserted&&!message.outgoing&&incomingOfferCanceled(peer.id(),message.number))receives.finishIncomingOffer(peer,message.number,"对方已取消发送",null);
            else publish();
            if(update&&message.outgoing)retryAfterTask();
            if(inserted&&!message.outgoing)for(Protocol.Attachment file:message.files)if(incomingOfferCanceled(peer.id(),message.number,file.id)&&!incomingOfferCanceled(peer.id(),message.number))receives.finishIncomingOffer(peer,message.number,"对方已取消发送",null,file.id);
            if(inserted && !update && message.outgoing)main.post(()->{
                if(currentConnection(epoch))for(Observer observer:new ArrayList<>(observers))observer.sent(peer.id());
            });
            if(inserted&&!update&&!message.outgoing) main.post(()->{
                if(!currentConnection(epoch)||disconnecting||incomingOfferCanceled(peer.id(),message.number)) return;
                receives.enqueue(peer,message);
                if(!peer.id().equals(activePeer)&&(Build.VERSION.SDK_INT<33||checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED)) {
                    String sender=conversations.stream().filter(c->c.peer.id().equals(peer.id())).map(ChatStore.Conversation::displayName).findFirst().orElse(peer.name);
                    getSystemService(NotificationManager.class).notify(2,notification("messages",sender,message.files.isEmpty()?"收到一条局域网消息":storage.automatic()?"收到文件，正在自动接收":"收到文件邀请",false));
                }
            });
        });
    }
    static String replySummary(LanNode.Message message){String text=message.text==null?"":message.text;if(text.trim().isEmpty())text=String.join("、",message.files.stream().map(file->file.name).collect(java.util.stream.Collectors.toList()));return Protocol.prefix(MessageText.normalizeLineBreaks(text).replace('\n',' '),120);}
    void receiveSettingsChanged() {
        LanNode current=node;if(current!=null)current.setConcurrentReceiveLimit(concurrentReceiveLimit());
        boolean enabled=storage.autoRetry();
        if(enabled&&!autoRetryEnabled){networkRecoveryEpoch.incrementAndGet();scheduleAutoRetry();}
        autoRetryEnabled=enabled;drainReceives();changed();
    }
    private static void applyProfile(LanNode target,SharedPreferences prefs) {
        target.setConcurrentReceiveLimit(concurrentReceiveLimit(prefs));
        String avatar=Protocol.normalizeAvatar(prefs.getString("avatar","default"));
        target.setAvatar(avatar==null?"default":avatar);
        target.nickname=prefs.getString("name",Build.MODEL);
        target.group=prefs.getString("group","我的局域网");
        target.setPendingFileLimit(SendFiles.limit(prefs,"pending_file_limit",10000));
    }
    void profileSettingsChanged() {
        LanNode current=node;
        if(current!=null){
            applyProfile(current,getSharedPreferences("settings",MODE_PRIVATE));
            refresh();
        }
    }
    void avatarSettingsChanged() { profileSettingsChanged(); }
    // 首次收到的邀请可能还没有逐附件进度行。重启会清空 waiting，删除前要从数据库核对。
    private boolean hasWaitingInvitation(String peer,List<LanNode.Message> incoming) {
        for(LanNode.Message message:incoming) {
            if(wasStored(message.state)||"已拒绝".equals(message.state)||"对方已取消发送".equals(message.state))continue;
            for(Protocol.Attachment file:message.files) {
                if(!SecureIdentity.validFingerprint(file.sha256))continue;
                ChatStore.TransferState saved=store.transfer(fileKey(peer,message.number,file.id,false));
                if(saved!=null && !saved.state.startsWith("待接收") && !saved.state.equals("等待接收"))continue;
                File local=receivedFile(peer,message.number,file);
                if(!local.isFile() && storage.saved(local)==null)return true;
            }
        }
        return false;
    }
    void deleteAttachmentRecord(LanNode.Peer peer,LanNode.Message message,int fileId) {
        Runnable remove=()->{
            store.deleteAttachmentRecord(peer.id(),message.number,message.outgoing,fileId);
            String key=fileKey(peer.id(),message.number,fileId,message.outgoing);
            main.post(()->{fileProgress.remove(key);replayProgress.remove(key);outgoingExists.remove(key);notifyTransfers.run();});
            publish();
        };
        if("已导入记录".equals(message.state)){queue(remove);return;}
        if(!message.outgoing){
            FileProgress progress=progress(peer.id(),message.number,fileId,false);
            if(progress!=null&&wasStored(progress.state)&&!activeReceives.containsKey(fileKey(peer.id(),message.number,fileId,false))){queue(remove);return;}
            receives.reject(peer,message.number,fileId,remove);return;
        }
        queue(()->{try {
            LanNode current=node;
            ChatStore.TransferState progress=store.transfer(fileKey(peer.id(),message.number,fileId,true));
            if(current==null&&(progress==null||!Arrays.asList("对方已校验保存","已取消发送","对方已拒绝").contains(progress.state)))throw new IOException("请先连接，再停止此附件的发送并删除记录");
            if(current!=null)current.cancelOutgoingFile(peer.id(),message.number,fileId,message.state,true);
            remove.run();
        }catch(Exception error){fail(error);}});
    }
    void deleteMessages(String peer,List<LanNode.Message> messages,Consumer<Boolean> done) {
        LanNode current=node;
        boolean pending=messages.stream().anyMatch(message->waiting.values().stream().anyMatch(r->!message.outgoing&&r.peer.id().equals(peer)&&r.packet==message.number)
            ||message.outgoing&&current!=null&&current.hasActiveOutgoingTransfer(peer,message.number)||message.files.stream().anyMatch(file->{
            FileProgress progress=progress(peer,message.number,file.id,message.outgoing);
            return progress!=null&&progress.live&&TransferStage.active(progress.state)
                &&(message.outgoing?offering(peer,message.number,file.id):activeReceives.containsKey(fileKey(peer,message.number,file.id,false)));
        }));
        if(pending){showError("请先完成、拒绝或取消选中消息的文件任务，再删除记录");done.accept(false);return;}
        List<LanNode.Message> selected=new ArrayList<>(messages);
        queue(()->{
            try {
                LanNode active=node;
                List<LanNode.Message> incoming=new ArrayList<>();
                for(LanNode.Message message:selected)if(!message.outgoing) {
                    LanNode.Message stored=store.findMessage(peer,message.number,false);
                    if(stored!=null)incoming.add(stored);
                }
                if(hasWaitingInvitation(peer,incoming)||selected.stream().anyMatch(message->message.outgoing&&active!=null&&active.hasActiveOutgoingTransfer(peer,message.number))) {
                    showError("请先完成、拒绝或取消选中消息的文件任务，再删除记录");
                    main.post(()->{
                        if(!stopped)done.accept(false);
                    });
                    return;
                }
                for(LanNode.Message message:selected)if(message.outgoing&&active!=null)active.cancelUndeliveredOutgoing(peer,message.number,message.state,false);
                if(active==null){
                    Set<Long> unconfirmed=new HashSet<>(store.unconfirmedOutgoingPackets(peer));
                    List<Long> packets=selected.stream().filter(message->message.outgoing
                        &&unconfirmed.contains(message.number)).map(message->message.number).collect(java.util.stream.Collectors.toList());
                    LanNode.cancelStoredOffers(new File(getFilesDir(),"security"),peer,packets);
                }
                LanNode.Peer sender=store.findPeer(peer);
                if(sender!=null)for(LanNode.Message message:incoming)deleteIncomingPartials(sender,message);
                store.deleteMessages(peer,selected);
                Set<String> removed=new HashSet<>();
                for(LanNode.Message message:selected){removed.add(peer+"/"+message.number+"/"+message.outgoing);if(message.outgoing)retrying.remove(peer+"/"+message.number);}
                java.util.function.Predicate<String> belongs=key->{int end=key.lastIndexOf('/'),file=end<0?-1:key.lastIndexOf('/',end-1);
                    return file>=0&&removed.contains(key.substring(0,file)+key.substring(end));};
                synchronized(outgoingExists){outgoingExists.keySet().removeIf(belongs);}
                for(String key:receivedBefore)if(belongs.test(key))rememberReceivedBefore(key,false);
                main.post(()->{
                    replayProgress.keySet().removeIf(belongs);fileProgress.keySet().removeIf(belongs);
                    notifyTransfers.run();
                });
                publish();
                main.post(()->{
                    if(!stopped)done.accept(true);
                });
            }
            catch(Exception error){fail(error);main.post(()->{if(!stopped)done.accept(false);});}
        });
    }
    private void drainReceives() { receives.drain(); }
    void observe(Observer o) { observers.add(o); o.changed(); }
    void remove(Observer o) { observers.remove(o); }
    List<ChatStore.Conversation> conversations() { return conversations.stream().filter(c->!c.hidden).collect(java.util.stream.Collectors.toList()); }
    List<ChatStore.Conversation> hiddenConversations() { return conversations.stream().filter(c->c.hidden).collect(java.util.stream.Collectors.toList()); }
    void editConversation(String id,String note,boolean pinned) {
        if(note.length()>64){showError("备注最多 64 个字符");return;}
        queue(()->{store.edit(id,note,pinned);publish();});
    }
    void removeConversation(String id,boolean clear,boolean hide,Consumer<Boolean> done) {
        LanNode current=node;
        if(clear && (busy() || current!=null&&current.hasActiveOutgoingTransfer(id) || waiting.values().stream().anyMatch(r->r.peer.id().equals(id)))) {
            showError("请先完成、拒绝或取消文件任务，再清空记录");
            done.accept(false);
            return;
        }
        queue(()->{try {
            LanNode active=node;
            if(clear&&active!=null&&active.hasActiveOutgoingTransfer(id)){showError("请先完成、拒绝或取消文件任务，再清空记录");main.post(()->done.accept(false));return;}
            if(clear) {
                List<LanNode.Message> incoming=store.incomingAttachments(id);
                if(hasWaitingInvitation(id,incoming)) {
                    showError("请先接收或拒绝待接收的文件，再清空记录");
                    main.post(()->done.accept(false));return;
                }
                List<Long> packets=store.unconfirmedOutgoingPackets(id);
                if(active!=null)active.cancelUndeliveredOutgoingForPeer(id,packets);else LanNode.cancelStoredOffers(new File(getFilesDir(),"security"),id,packets);
                LanNode.Peer peer=store.findPeer(id);
                if(peer!=null)for(LanNode.Message message:incoming)deleteIncomingPartials(peer,message);
            }
            store.remove(id,clear,hide);
            if(clear){retrying.removeIf(key->key.startsWith(id+"/"));synchronized(outgoingExists){outgoingExists.keySet().removeIf(key->key.startsWith(id+"/"));}
                for(String key:receivedBefore)if(key.startsWith(id+"/"))rememberReceivedBefore(key,false);}
            publish();main.post(()->{if(clear){fileProgress.keySet().removeIf(key->key.startsWith(id+"/"));replayProgress.keySet().removeIf(key->key.startsWith(id+"/"));notifyTransfers.run();}done.accept(true);});
        }catch(Exception e){fail(e);main.post(()->done.accept(false));}});
    }
    boolean online() { LanNode current=node;return current!=null && !connecting && current.networkAvailable(); }
    private void updateNetworkStatus(boolean available,String reason) {
        if(node==null || connecting || stopped)return;
        boolean normal=available && reason.isEmpty();
        String next=normal?"已连接 · UDP / TCP "+connectedPort:reason;
        if(next.equals(status))return;
        if(available&&!networkReady)diagnostics.record(Diagnostics.Event.Connected);
        else if(!available)diagnostics.record(Diagnostics.Event.NetworkWaiting);
        boolean recovered=available&&!networkReady;
        networkReady=available;
        status=next;changed();
        getSystemService(NotificationManager.class).notify(1,notification("connection","飞Q正在运行",normal?"可接收局域网消息 · 点击返回":status,true));
        if(available && online()){if(sharedFiles==null)restoreSharing();drainReceives();}
        if(recovered){networkRecoveryEpoch.incrementAndGet();scheduleAutoRetry();}
    }
    SharedFiles sharedFiles() { return sharedFiles; }
    private void closeSharing() { sharingEpoch++; if(sharedFiles!=null){sharedFiles.close();sharedFiles=null;} }
    void stopSharing() { closeSharing();try{new SharedFolderSettings(this).stop();}catch(IOException e){showError(e.getMessage());} }
    void restoreSharing() {
        SharedFolderSettings saved=new SharedFolderSettings(this);
        try{if(saved.enabled()&&!saved.trees().isEmpty())shareFolders(saved.trees(),ignored->{});}catch(IOException e){showError(e.getMessage());}
    }
    void shareFolder(Uri tree,Consumer<Boolean> done) {
        try {
            List<Uri> trees=new SharedFolderSettings(this).trees();if(!trees.contains(tree))trees.add(tree);
            shareFolders(trees,done);
        }catch(IOException e){showError(e.getMessage());done.accept(false);}
    }
    void removeSharedFolder(Uri tree,Consumer<Boolean> done) {
        try {
            SharedFolderSettings settings=new SharedFolderSettings(this);List<Uri> trees=settings.trees();trees.remove(tree);
            if(sharedFiles!=null&&!trees.isEmpty()){shareFolders(trees,success->{if(!success)closeSharing();done.accept(success);});return;}
            closeSharing();settings.save(trees,false);done.accept(true);
        }catch(IOException e){showError(e.getMessage());done.accept(false);}
    }
    void shareFolders(List<Uri> folders,Consumer<Boolean> done) {
        if(!online()){showError("请先连接局域网");done.accept(false);return;}
        List<Uri> trees=new ArrayList<>(new LinkedHashSet<>(folders));
        if(trees.isEmpty()||trees.size()>20){showError("请选择 1–20 个共享文件夹");done.accept(false);return;}
        SharedFiles active=sharedFiles;long version=++sharingEpoch,connection=connectionEpoch;int port=ToolsHttp.portFor(connectedPort);
        io.execute(()->{
            try {
                SharedFolderSettings settings=new SharedFolderSettings(this);for(Uri tree:trees)settings.requireGrant(tree);
                if(active!=null){
                    active.updateFolders(trees);
                    main.post(()->{
                        if(stopped||version!=sharingEpoch||connection!=connectionEpoch||sharedFiles!=active){done.accept(false);return;}
                        try{settings.save(trees,true);done.accept(true);}
                        catch(IOException e){closeSharing();showError(e.getMessage());done.accept(false);}
                    });
                    return;
                }
                SharedFiles next=sharedFactory.create(trees,port);
                main.post(()->{
                    if(stopped||version!=sharingEpoch||connection!=connectionEpoch){next.close();done.accept(false);return;}
                    try{settings.save(trees,true);sharedFiles=next;done.accept(true);}
                    catch(IOException e){next.close();showError(e.getMessage());done.accept(false);}
                });
            }catch(Exception e){main.post(()->{if(!stopped&&version==sharingEpoch){showError("共享未开启："+e.getMessage());done.accept(false);}});}
        });
    }
    boolean busy() { return busy.get()||!activeReceives.isEmpty(); }
    String status() { return status; }
    String contactStatus() {
        LanNode current=node;
        if(current==null || !online())return status;
        long onlineCount=conversations.stream().filter(item->!item.hidden && item.peer.online).count();
        String warning=current.networkStatus();
        return onlineCount==0 && !warning.isEmpty()?warning:onlineCount+" 人在线";
    }
    String connectionDetails() {
        LanNode current=node;
        String details=status;
        if(current!=null) {
            String reason=current.networkStatus();
            String portState=current.networkAvailable()?"UDP / TCP "+current.port()+" 已监听":"端口 "+current.port();
            details=current.networkDescription()+"\n"+portState+(reason.isEmpty()?"":" · "+reason);
        }
        return details+"\n未发现设备：确认对方已连接、端口一致，检查防火墙和热点的设备隔离。VPN 需允许局域网，可在“添加联系人”中输入对方 IPv4。";
    }
    // 工作线程结束到主线程终态回调之间，不能继续显示“尚未发送”的旧准备提示。
    String transferStatus() { String current=busy()?transferStatus:transferOutcome;return queuedTransfers.isEmpty()?current:current+" · "+queuedTransfers.size()+" 项排队中"; }
    void active(String peer) {
        String target=peer==null?"":peer; activePeer=target;
        if(!target.isEmpty()) queue(()->{ store.read(target); publish(); });
    }
    static final class ChatPage {
        final List<LanNode.Message> rows;
        final Map<String,Uri> files=new HashMap<>();
        final Set<String> unavailable=new HashSet<>();
        final Map<String,int[]> media=new HashMap<>();
        final Map<String,FileProgress> progress;
        ChatPage(List<LanNode.Message> rows,Map<String,FileProgress> progress){this.rows=rows;this.progress=progress;}
    }
    private final ChatPageResolver chatPages=new ChatPageResolver(this);
    ChatPage resolveChatPage(String peer,List<LanNode.Message> rows,Map<String,FileProgress> progress,java.util.function.BooleanSupplier current) {
        return chatPages.resolve(store,storage,peer,rows,progress,current);
    }
    void chatPage(String peer,LanNode.Message anchor,java.util.function.BooleanSupplier current,Consumer<ChatPage> result,Consumer<String> error) {
        Map<String,FileProgress> before=new HashMap<>(fileProgress);
        queue(()->{
            if(!current.getAsBoolean())return;
            try {
                List<LanNode.Message> rows=anchor==null?store.history(peer):store.historyAround(peer,anchor);
                ChatPage page=resolveChatPage(peer,rows,before,current);
                main.post(()->{if(!stopped&&current.getAsBoolean())result.accept(page);});
            }catch(RuntimeException failure){main.post(()->{if(!stopped&&current.getAsBoolean())error.accept("读取聊天记录失败："+failure.getMessage());});}
        });
    }
    void searchHistory(String peer,String query,int number,ChatStore.HistoryIndex index,java.util.function.BooleanSupplier current,Consumer<ChatStore.HistoryPage> result,Consumer<String> error) {
        searchHistory(peer,query,number,index,current,result,error,0);
    }
    void searchHistory(String peer,String query,int number,ChatStore.HistoryIndex index,java.util.function.BooleanSupplier current,Consumer<ChatStore.HistoryPage> result,Consumer<String> error,int category) {
        if(stopped)return;
        archive.execute(()->{
            if(!current.getAsBoolean() || stopped)return;
            try(ChatStore reader=new ChatStore(this)) {
                ChatStore.HistoryPage page=reader.search(peer,query,number,index,()->!stopped && current.getAsBoolean(),category);
                main.post(()->{if(!stopped && current.getAsBoolean())result.accept(page);});
            } catch(RuntimeException failure){main.post(()->{if(!stopped && current.getAsBoolean())error.accept("读取聊天记录失败："+failure.getMessage());});}
        });
    }
    static final class BrowsePage {
        final ChatStore.HistoryPage history;final ChatPage snapshot;
        BrowsePage(ChatStore.HistoryPage history,ChatPage snapshot){this.history=history;this.snapshot=snapshot;}
    }
    void browseHistory(String peer,int category,int page,java.util.function.BooleanSupplier current,Consumer<BrowsePage> ready,Consumer<String> error) {
        browseHistory(peer,category,page,current,ready,error,"");
    }
    void browseHistory(String peer,int category,int page,java.util.function.BooleanSupplier current,Consumer<BrowsePage> ready,Consumer<String> error,String query) {
        Map<String,FileProgress> progress=new HashMap<>(fileProgress);
        archive.execute(()->{
            try(ChatStore reader=new ChatStore(this)) {
                ChatStore.HistoryPage found=reader.search(peer,query,page,null,current,category);
                ChatPage snapshot=chatPages.resolve(reader,storage,peer,found.rows,progress,current);
                main.post(()->{if(!stopped&&current.getAsBoolean())ready.accept(new BrowsePage(found,snapshot));});
            }catch(RuntimeException failure){main.post(()->{if(current.getAsBoolean())error.accept("读取分类失败："+failure.getMessage());});}
        });
    }
    void changed() { if(!notificationQueued){notificationQueued=true;main.postDelayed(notifyChanges,60);} }
    private void requestPublish() {
        if(stopped||!publishQueued.compareAndSet(false,true))return;
        queue(()->{publishQueued.set(false);publish();});
    }
    boolean queue(Runnable job) {
        if (stopped) return false;
        try { io.execute(()->{ try { job.run(); } catch (Exception e) { fail(e); } });return true; } catch (RejectedExecutionException ignored) {return false;}
    }
    void publish() {
        LanNode current=node; Map<String,LanNode.Peer> live=new HashMap<>();
        if (current!=null) {List<LanNode.Peer> peers=current.peers();store.peers(peers);for(LanNode.Peer p:peers)live.put(p.id(),p);}
        Set<String> onlinePeers=new HashSet<>();boolean newOnline=false;
        for(LanNode.Peer peer:live.values())if(peer.online) {
            onlinePeers.add(peer.id());
            if(!lastOnlinePeers.contains(peer.id())) {peerOnlineGeneration.put(peer.id(),peerOnlineGeneration.getOrDefault(peer.id(),0L)+1);newOnline=true;}
        }
        lastOnlinePeers=onlinePeers;
        if(newOnline)scheduleAutoRetry();
        List<ChatStore.Conversation> list=store.conversations();
        for (ChatStore.Conversation item:list) if (live.containsKey(item.peer.id())) item.peer=live.get(item.peer.id());
        // 在线状态只参与展示排序，不改写消息时间；置顶即使离线也留在普通会话之前。
        list.sort(Comparator.comparingInt((ChatStore.Conversation c)->c.pinned?0:c.peer.online?1:2)
            .thenComparing(Comparator.comparingLong((ChatStore.Conversation c)->c.time).reversed())
            .thenComparing(ChatStore.Conversation::displayName,String.CASE_INSENSITIVE_ORDER).thenComparing(c->c.peer.id()));
        main.post(()->{ if (!stopped) { conversations=list; changed(); } });
    }
    private boolean autoRetryReady(LinkedHashMap<String,AutoRetryAttempt> tried,String key,String token) {
        synchronized(tried){
            AutoRetryAttempt previous=tried.get(key);
            if(previous==null||!token.equals(previous.token))return true;
            if(previous.count>=4)return false;
            if(android.os.SystemClock.elapsedRealtime()>=previous.next)return true;
            retryAfterTask();return false;
        }
    }
    private static boolean markAutoRetry(LinkedHashMap<String,AutoRetryAttempt> tried,String key,String token) {
        synchronized(tried){
            AutoRetryAttempt previous=tried.get(key);
            if(previous!=null&&token.equals(previous.token)&&
                (previous.count>=4||android.os.SystemClock.elapsedRealtime()<previous.next))return false;
            if(previous==null&&tried.size()>=4096)tried.remove(tried.keySet().iterator().next());
            if(previous==null||!token.equals(previous.token))previous=new AutoRetryAttempt(token);
            previous.count++;previous.next=android.os.SystemClock.elapsedRealtime()+(previous.count==1?2000:previous.count==2?5000:15000);
            tried.put(key,previous);return true;
        }
    }
    void retryAfterTask() {
        // 恢复通知与失败落盘没有先后保证；任务释放资源后补扫，并合并密集通知。
        if(!stopped&&storage.autoRetry()&&autoRetryDelayed.compareAndSet(false,true))main.postDelayed(delayedAutoRetry,2000);
    }
    void scheduleAutoRetry() {
        if(stopped||!storage.autoRetry())return;
        if(!autoRetryQueued.compareAndSet(false,true)){autoRetryAgain.set(true);return;}
        long connection=connectionEpoch;
        queue(()->{
            LanNode current=node;
            if(!currentConnection(connection)||current==null||!current.networkAvailable()||!storage.autoRetry()){
                autoRetryQueued.set(false);
                if(autoRetryAgain.getAndSet(false))retryAfterTask();
                return;
            }
            long recovery=networkRecoveryEpoch.get();int transport=current.transportEpoch();
            Map<String,LanNode.Peer> peers=new HashMap<>();
            for(LanNode.Peer peer:current.peers())if(peer.online&&current.isPeerTrusted(peer))peers.put(peer.id(),peer);
            Map<String,Long> generations=new HashMap<>(peerOnlineGeneration);
            try{archive.execute(()->{try(ChatStore reader=new ChatStore(this)){
            if(!currentConnection(connection)||node!=current||transport!=current.transportEpoch())return;
            List<ChatStore.FileTask> tasks=reader.fileTasks();
            tasks.sort(Comparator.comparingLong(task->task.message.time));
            for(ChatStore.FileTask task:tasks) {
                LanNode.Peer peer=peers.get(task.peer);
                if(peer==null||task.message.outgoing||!SecureIdentity.validFingerprint(task.file.sha256))continue;
                String state=task.savedProgress==null?"等待接收":task.savedProgress.state;
                if(!ReceivedStorage.autoRetryReceiveState(state,storage.automatic()))continue;
                String token=recovery+":"+generations.getOrDefault(peer.id(),0L);
                String key=fileKey(task.peer,task.message.number,task.file.id,false);
                if(!autoRetryReady(autoRetriedReceives,key,token))continue;
                File target=receivedFile(peer,task.message.number,task.file);
                if(storage.exists(target)||storage.saved(target)!=null)continue;
                main.post(()->{
                    if(!currentConnection(connection)||node!=current||transport!=current.transportEpoch()||recovery!=networkRecoveryEpoch.get()||!storage.autoRetry()||!peer.online||!current.isPeerTrusted(peer)||incomingOfferCanceled(task.peer,task.message.number,task.file.id)||receivedFileOperations.contains(target))return;
                    FileProgress progress=progress(task.peer,task.message.number,task.file.id,false);
                    String latest=progress==null?state:progress.state;
                    if(!ReceivedStorage.autoRetryReceiveState(latest,storage.automatic()))return;
                    if(waiting.size()>=SendFiles.limit(getSharedPreferences("settings",MODE_PRIVATE),"pending_file_limit",10000)){retryAfterTask();return;}
                    if(!markAutoRetry(autoRetriedReceives,key,token))return;
                    ReceiveRequest request=new ReceiveRequest(peer,task.message.number,task.file);request.autoRetry=true;
                    waiting.put(target.getName(),request);
                    fileProgress(task.peer,task.message.number,task.file.id,false,progress==null?task.savedProgress==null?0:task.savedProgress.percent:progress.percent,"排队中",null);
                    drainReceives();
                });
            }
            for(LanNode.Peer peer:peers.values()) {
                String token=recovery+":"+generations.getOrDefault(peer.id(),0L);
                for(LanNode.Message message:reader.unconfirmedOutgoingMessages(peer.id(),64,
                    candidate->!retrying.contains(peer.id()+"/"+candidate.number)&&autoRetryReady(autoRetriedSends,peer.id()+"/"+candidate.number,token),true)) {
                    if(!currentConnection(connection)||node!=current||transport!=current.transportEpoch()||recovery!=networkRecoveryEpoch.get()||!storage.autoRetry()||!peer.online)break;
                    if(current.pendingMessageCount()+retrying.size()>=64){retryAfterTask();break;}
                    queue(()->{
                        if(!currentConnection(connection)||node!=current||transport!=current.transportEpoch()||recovery!=networkRecoveryEpoch.get()||!storage.autoRetry()||!peer.online)return;
                        if(current.pendingMessageCount()+retrying.size()>=64){retryAfterTask();return;}
                        LanNode.Message latest=store.findMessage(peer.id(),message.number,true);
                        if(latest==null||!Objects.equals(latest.state,message.state)||!markAutoRetry(autoRetriedSends,peer.id()+"/"+latest.number,token))return;
                        submitRetry(peer,latest,current,transport,true,()->currentConnection(connection)&&peer.online&&recovery==networkRecoveryEpoch.get()&&storage.autoRetry(),null);
                    });
                }
            }
            }catch(RuntimeException error){if(!stopped)fail(error);}finally{autoRetryQueued.set(false);if(autoRetryAgain.getAndSet(false))retryAfterTask();}});}
            catch(RejectedExecutionException closed){autoRetryQueued.set(false);}
        });
    }
    void refresh() {
        if(stopped)return;
        refreshAgain.set(true);if(!refreshQueued.compareAndSet(false,true))return;
        LanNode current=node;long epoch=connectionEpoch;
        // 扫描期间的新请求至少再执行一次，不能把 DHCP 就绪后的最后一次刷新丢掉。
        try {discovery.execute(()->{
            try {do {refreshAgain.set(false);if(current!=null&&node==current&&currentConnection(epoch))current.refresh();}while(refreshAgain.get()&&currentConnection(epoch));}
            catch(IOException e){if(currentConnection(epoch))fail(e);}
            finally{refreshQueued.set(false);if(refreshAgain.get()&&!stopped)refresh();}
        });}
        catch(RejectedExecutionException ignored){refreshQueued.set(false);}
    }
    // 回到前台只让维护线程单播复核在线联系人，不额外广播或访问系统网络接口。
    void verifyPresence() { LanNode current=node; if(current!=null&&!connecting&&!stopped) current.revalidate(); }
    void probe(String address) {
        if(stopped)return;long epoch=connectionEpoch;
        try {
            discovery.execute(()->{
                try {
                    if(currentConnection(epoch))requireNode().probe(LanNode.endpoint(address));
                }
                catch(IOException e){
                    if(currentConnection(epoch))fail(e);
                }
            });
        }
        catch(RejectedExecutionException ignored){
        }
    }
    LanNode requireNode() throws IOException {
        LanNode current=node;
        if (current==null||stopped||disconnecting) throw new IOException("请先连接局域网");
        if(!current.networkAvailable())throw new IOException(current.networkStatus());
        return current;
    }
    void send(LanNode.Peer peer,String text,Consumer<Boolean> done) {
        send(peer,text,true,done);
    }
    void send(LanNode.Peer peer,String text,boolean fromEditor,Consumer<Boolean> done) {
        DraftStore drafts=new DraftStore(this);
        DraftStore.Snapshot sent=fromEditor?drafts.snapshot(peer.id()):null;
        LanNode.Message reply=fromEditor?replyTarget(peer.id()):null;
        if(stopped){main.post(()->done.accept(false));return;}
        try {io.execute(()->{ try { sendContent(peer,text,Collections.emptyList(),reply); main.post(()->{
                if(sent!=null && sent.text.equals(text)) drafts.clearIfUnchanged(peer.id(),sent);
                clearReply(peer.id(),reply);
                changed(); done.accept(true);
            }); }
            catch (Exception e) { fail(e); main.post(()->done.accept(false)); } });}
        catch(RejectedExecutionException e){main.post(()->done.accept(false));}
    }
    void retryMessage(LanNode.Peer peer,LanNode.Message original,Consumer<Boolean> done) {
        queue(()->{
            try {
                LanNode.Message record=store.findMessage(peer.id(),original.number,true);
                if(record==null)throw new IOException("原消息已不存在");
                if(!(record.state.contains("未确认")||record.state.equals("发送失败"))) throw new IOException("此消息已经重发或已送达");
                LanNode current=requireNode();submitRetry(peer,record,current,current.transportEpoch(),current.isPeerTrusted(peer),()->node==current&&!stopped,done);
            }catch(Exception e){fail(e);main.post(()->done.accept(false));}
        });
    }
    private void submitRetry(LanNode.Peer peer,LanNode.Message record,LanNode current,int transport,boolean trusted,java.util.function.BooleanSupplier valid,Consumer<Boolean> done) {
        for(Protocol.Attachment file:record.files){
            ChatStore.TransferState saved=store.transfer(fileKey(peer.id(),record.number,file.id,true));
            if(saved!=null&&("已取消发送".equals(saved.state)||"对方已拒绝".equals(saved.state)))record.canceledFileIds.add(file.id);
        }
        String key=peer.id()+"/"+record.number;
        if(!retrying.add(key)){if(done!=null)main.post(()->done.accept(false));return;}
        try{(record.files.isEmpty()?textRetries:retries).execute(()->{
            boolean success=false;
            try{if(!valid.getAsBoolean()||!retrying.contains(key))throw new IOException("消息或网络已变化，未重发");
                current.retryMessage(peer,record,transport,trusted,()->valid.getAsBoolean()&&retrying.contains(key));success=true;}
            catch(Exception error){if(done!=null)fail(error);else diagnostics.record(Diagnostics.Event.TaskFailed);}
            boolean result=success;queue(()->{retrying.remove(key);retryAfterTask();if(done!=null)main.post(()->done.accept(result));});
        });}catch(RejectedExecutionException closed){retrying.remove(key);if(done!=null)main.post(()->done.accept(false));}
    }
    void forward(LanNode.Peer source,LanNode.Message message,LanNode.Peer target,Consumer<Boolean> done) {
        if(stopped||!online()){main.post(()->done.accept(false));showError("请先连接局域网");return;}
        if(message.files.isEmpty()) {
            queue(()->{try {sendContent(target,message.text,Collections.emptyList());main.post(()->done.accept(true));}
                catch(Exception e){fail(e);main.post(()->done.accept(false));}});
            return;
        }
        try{requireNode().requireSecurePeer(target);}catch(IOException error){showError(error.getMessage());main.post(()->done.accept(false));return;}
        AtomicBoolean success=new AtomicBoolean();
        Set<File> reading=new HashSet<>();
        if(!message.outgoing)for(Protocol.Attachment file:message.files) {
            File local=receivedFile(source,message.number,file);
            if(reading.contains(local))continue;
            if(!receivedFileOperations.add(local)) {
                receivedFileOperations.removeAll(reading);showError("此文件正在接收或处理，请稍后转发");done.accept(false);return;
            }
            reading.add(local);
        }
        transferJob(task->{
            List<File> files=new ArrayList<>();
            try {
                // 转发不走普通输入发送的草稿清理路径；为目标重新生成消息号及授权。
                if(message.outgoing&&message.localPaths.size()!=message.files.size())throw new IOException("旧发送记录没有原文件位置，请重新选择原文件发送");
                int index=0;
                for(Protocol.Attachment attachment:message.files){
                    checkTransfer(task);
                    if(!Protocol.safeName(attachment.name))throw new IOException("附件名称不安全");
                    String origin=message.outgoing?message.localPaths.get(index++):null;
                    File local=message.outgoing?new File(origin):receivedFile(source,message.number,attachment);
                    Uri exported=origin!=null&&origin.startsWith("uri:")?Uri.parse(origin.substring(4)):!message.outgoing&&!local.isFile()?storage.existingSaved(local):null;
                    if(exported==null&&(!local.isFile()||local.length()!=attachment.size))throw new IOException("附件尚未接收或本机文件已删除，请先接收或重新选择文件");
                    // 与普通批量发送一样逐文件隔离；同名附件仍保留原名和独立授权。
                    File folder=new File(directory("offers"),UUID.randomUUID().toString());
                    if(!folder.mkdir())throw new IOException("无法暂存转发附件");
                    File copy=new File(folder,attachment.name);
                    files.add(copy);
                    try(InputStream input=exported==null?new FileInputStream(local):getContentResolver().openInputStream(exported);OutputStream output=new FileOutputStream(copy)){
                        copy(input,output,task,remaining(folder),"暂存空间不足");
                    }
                    if(copy.length()!=attachment.size)throw new IOException("附件大小已改变，请重新选择文件发送");
                    if(attachment.sha256!=null&&!SecureIdentity.hashFile(copy).equals(attachment.sha256))throw new IOException("附件内容已改变，请重新选择文件发送");
                }
                checkTransfer(task);
                sendContent(target,message.text,files);
                success.set(true);
            }finally {
                if(!success.get()) {
                    IOException cleanupFailure=null;
                    for(File file:files) try {Files.deleteIfExists(file.toPath());Files.deleteIfExists(file.getParentFile().toPath());}
                    catch(IOException e) {if(cleanupFailure==null)cleanupFailure=new IOException("转发失败，部分暂存副本未清除，可在设置中清理发送缓存");cleanupFailure.addSuppressed(e);}
                    if(cleanupFailure!=null)throw cleanupFailure;
                }
            }
        },()->{receivedFileOperations.removeAll(reading);main.post(()->done.accept(success.get()));});
    }
    private synchronized void sendContent(LanNode.Peer peer,String text,List<File> files) throws IOException {
        sendContent(peer,text,files,null);
    }
    private synchronized void sendContent(LanNode.Peer peer,String text,List<File> files,LanNode.Message reply) throws IOException {
        LanNode current=requireNode();
        if(!MessageText.asFile(text)){current.sendReply(peer,text,files,reply,null);return;}
        current.requireSecurePeer(peer);
        if(text.length()>MessageText.INPUT_LIMIT||text.indexOf(0)>=0)throw new IOException("正文超过 1,048,576 个字符或含有空字符，请直接选择文件发送");
        if(files.size()>=20)throw new IOException("超长正文需要一个 TXT 附件位置，请最多选择 19 个其他文件");
        java.nio.ByteBuffer encoded=StandardCharsets.UTF_8.newEncoder().encode(java.nio.CharBuffer.wrap(text));
        byte[] bytes=new byte[encoded.remaining()];encoded.get(bytes);
        cleanStaging();File offers=directory("offers");
        long used=0;File[] folders=offers.listFiles();
        if(folders==null)throw new IOException("无法读取发送缓存");
        for(File folder:folders){File[] entries=folder.listFiles();if(entries!=null)for(File entry:entries)if(entry.getName().startsWith("消息-")&&entry.getName().endsWith(".txt"))used+=entry.length();}
        if(used+bytes.length>64L*1024*1024)throw new IOException("长文本缓存已达 64 MiB，请在设置中清理发送缓存后重试");
        quota(offers,bytes.length);File folder=new File(offers,UUID.randomUUID().toString());
        if(!folder.mkdir())throw new IOException("无法暂存长文本");
        File file=new File(folder,"消息-"+System.currentTimeMillis()+".txt");boolean sent=false;
        try {
            try(OutputStream output=new FileOutputStream(file)){output.write(bytes);}
            List<File> all=new ArrayList<>(files);all.add(file);
            current.sendReply(peer,"长文本已转为 TXT，打开附件查看完整内容。",all,reply,null);sent=true;
        } finally {if(!sent){Files.deleteIfExists(file.toPath());Files.deleteIfExists(folder.toPath());}}
    }
    void disconnect() {
        shizukuClipboard.suspend();
        receives.networkReset();
        clipboardInbox.clear();
        replayProgress.clear();
        stopGuest();
        cancelQueuedTransfers();
        closeGateways();
        PhoneRemoteService.stopActive();
        closeSharing();
        diagnostics.record(Diagnostics.Event.Disconnected);
        getSharedPreferences("settings",MODE_PRIVATE).edit().putBoolean("connection_enabled",false).apply();
        synchronized(connectionLock) {
            if(stopped) return;
            long epoch=++connectionEpoch; LanNode old=node; node=null; disconnecting=true; connecting=false; networkReady=false;status="正在断开…";
            if(old!=null)old.stopListening();
            LanNode starting=startingNode;startingNode=null;
            if(starting!=null)starting.stopListening();
            // 网络立即停止；记录落盘仍与建连串行，旧完成回调不得停止新连接。
            io.execute(()->{ if(old!=null) old.close(); try { publish(); } catch(Exception e) { fail(e); }
                main.post(()->{ if(!currentConnection(epoch)) return; disconnecting=false; status="已断开"; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); changed(); }); });
        }
        waiting.clear(); cancelTransfer(); releaseNetwork(); changed();
        for(Map.Entry<String,FileProgress> entry:fileProgress.entrySet()) {
            FileProgress value=entry.getValue();if(TransferStage.active(value.state))entry.setValue(new FileProgress(value.percent,"连接已断开",null));
        }
        main.removeCallbacks(notifyTransfers);main.post(notifyTransfers);
    }
    private void releaseNetwork() {
        releaseBackgroundLocks();
        if (multicast!=null && multicast.isHeld()) multicast.release(); multicast=null;
        if (callback!=null && connectivity!=null) { try { connectivity.unregisterNetworkCallback(callback); } catch (RuntimeException ignored) { } } callback=null;
        if (tetherReceiver!=null) { try { unregisterReceiver(tetherReceiver); } catch (RuntimeException ignored) { } } tetherReceiver=null;
        LanNetwork route=lanNetwork;lanNetwork=null;if(route!=null)route.clearTrackedNetworks();
    }
    @android.annotation.SuppressLint("WakelockTimeout")
    void backgroundSettingsChanged(){
        shizukuClipboard.stateChanged();
        releaseBackgroundLocks();
        if(node==null||stopped||disconnecting||!getSharedPreferences("settings",MODE_PRIVATE).getBoolean("keep_background",true)&&!clipboardSync.anyEnabled())return;
        // 锁随用户开启的前台连接生存；断开、销毁和关闭此设置均立即释放。
        try {
            PowerManager power=getSystemService(PowerManager.class);
            cpuLock=power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"FeiqLight:connection");cpuLock.setReferenceCounted(false);cpuLock.acquire();
            WifiManager wifi=(WifiManager)getApplicationContext().getSystemService(WIFI_SERVICE);
            if(wifi!=null){wifiLock=wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,"FeiqLight:connection");wifiLock.setReferenceCounted(false);wifiLock.acquire();}
        }catch(RuntimeException e){releaseBackgroundLocks();showError("后台连接保护未开启："+e.getMessage());}
    }
    private void releaseBackgroundLocks(){
        if(cpuLock!=null&&cpuLock.isHeld())cpuLock.release();cpuLock=null;
        if(wifiLock!=null&&wifiLock.isHeld())wifiLock.release();wifiLock=null;
    }
    void cancelTransfer() { LanNode.Transfer task=transfer;if(task!=null)task.close();for(ReceiveRequest request:activeReceives.values()){if(request.task!=null)request.task.close();receives.discardReceiveBatch(request);} }
    void receiveJob(ReceiveRequest request,Throwing job,Runnable finished) {
        String key=fileKey(request.peer.id(),request.packet,request.file.id,false);
        LanNode.Transfer task=new LanNode.Transfer();request.task=task;activeReceives.put(key,request);
        diagnostics.record(Diagnostics.Event.TaskStarted);
        try { receiveWorker.execute(()->{
            try {checkTransfer(task);job.run(task);}
            catch(Exception error){diagnostics.record(Diagnostics.Event.TaskFailed);if(!task.isCancelled())fail(error);}
            finally { main.post(()->{try{finished.run();}finally{
                activeReceives.remove(key,request);
                if(!stopped){drainReceives();changed();retryAfterTask();}
            }}); }
        }); }catch(RejectedExecutionException error){activeReceives.remove(key,request);finished.run();if(!stopped)showError("接收服务已停止");}
    }
    private void transferJob(Throwing job) {
        transferJob(job,()->{});
    }
    private boolean transferJob(Throwing job,Runnable finished) {
        return transferJob(job,finished,"文件任务已完成","已取消，可重新操作");
    }
    boolean transferJob(Throwing job,Runnable finished,String completion,String cancellation) {
        return transferJob(job,finished,completion,cancellation,false);
    }
    boolean transferJob(Throwing job,Runnable finished,String completion,String cancellation,boolean allowQueue) {
        return transferJob(job,finished,completion,cancellation,allowQueue,null);
    }
    boolean transferJob(Throwing job,Runnable finished,String completion,String cancellation,boolean allowQueue,SendPreparationQueue.Preparation preparation) {
        AtomicBoolean finishedOnce=new AtomicBoolean();
        Runnable cleanup=()->{if(finishedOnce.compareAndSet(false,true)) try {finished.run();} catch(RuntimeException e){fail(e);}};
        if(stopped||disconnecting){cleanup.run();showError("文件服务已停止，请重新连接");return false;}
        if(!busy.compareAndSet(false,true)) {
            // 输入法授权需及时释放，删除/清理也不能延后影响后来收到的文件。
            if(!allowQueue){cleanup.run();showError("已有文件任务，请等待或取消");return false;}
            if(preparation!=null)preparation.state="已排队 · 尚未发送";
            return preparations.enqueue(()->transferJob(job,cleanup,completion,cancellation,true,preparation),cleanup,preparation);
        }
        transferCleanup=cleanup;
        long epoch=transferEpoch.incrementAndGet();
        LanNode.Transfer task=new LanNode.Transfer(); transfer=task; transferStatus="准备文件…";diagnostics.record(Diagnostics.Event.TaskStarted); changed();
        if(preparation!=null){preparation.task=task;if(preparation.canceled)task.close();}
        task.preparation=new LanNode.Progress() {
            private String stage="正在准备";
            @Override public void stage(String value){stage=value;}
            @Override public void update(int percent){update(percent,0);}
            @Override public void update(int percent,double speed){String label=stage+" "+percent+"%"+(speed>0?" · "+String.format(Locale.ROOT,"%.1f MiB/s",speed/1048576.0):"");main.post(()->{if(!stopped&&transfer==task&&!task.isCancelled()){transferStatus=label;if(preparation!=null)preparation.state=label;changed();}});}
        };
        try { transferWorker.execute(()->{
            String result=completion;
            try { checkTransfer(task);if(preparation!=null)preparations.validate(preparation);job.run(task);diagnostics.record(Diagnostics.Event.TaskCompleted); }
            catch(Exception e) {
                result=completion.isEmpty()&&cancellation.isEmpty()?"":task.isCancelled()?cancellation:"文件任务失败："+e.getMessage();
                diagnostics.record(task.isCancelled()?Diagnostics.Event.TaskCancelled:Diagnostics.Event.TaskFailed);
                fail(e);
            }
            finally {
                cleanup.run(); if(transferCleanup==cleanup) transferCleanup=null;
                String outcome=result; transferOutcome=outcome;transfer=null;busy.set(false);
                main.post(()->{
                    if(!stopped&&transferEpoch.get()==epoch) {
                        transferStatus=outcome;
                        changed();
                        if(!preparations.startNext())drainReceives();
                    }
                });
            }
        }); return true; } catch(RejectedExecutionException e) { cleanup.run(); transferCleanup=null; transfer=null; busy.set(false); if(!stopped) showError("文件服务已停止，请重新连接"); return false; }
    }
    interface Throwing { void run(LanNode.Transfer task) throws Exception; }
    static void checkTransfer(LanNode.Transfer task) throws IOException {
        if(task.isCancelled()||Thread.currentThread().isInterrupted()) throw new IOException("文件任务已取消");
    }
    File directory(String name) throws IOException {
        File directory=new File(getFilesDir(),name); if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("无法创建应用文件目录"); return directory;
    }
    private long remaining(File directory) throws IOException {
        return LanNode.availableSpace(directory);
    }
    private void quota(File directory,long extra) throws IOException {
        LanNode.requireSpace(directory,extra);
    }
    void cleanStaging() throws IOException {
        cleanStaging(node);
        cleanReceivedPartials();
    }
    private void cleanStaging(LanNode current) throws IOException {
        if(current==null)return;
        File[] folders=directory("offers").listFiles();
        if (folders!=null) for (File folder:folders) if (folder.lastModified()<System.currentTimeMillis()-TimeUnit.DAYS.toMillis(7)) {
            File[] files=folder.listFiles();
            if(files==null||Arrays.stream(files).anyMatch(current::isOffered)) continue;
            for(File file:files)if(file.isFile())Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(folder.toPath());
        }
    }
    private void cleanReceivedPartials() throws IOException {
        // 启动/选文件不能删除可恢复断点；只回收一天未写入的残片。
        File[] received=directory("received").listFiles();
        long cutoff=System.currentTimeMillis()-TimeUnit.DAYS.toMillis(1);
        if(received!=null)for(File file:received)if(file.getName().endsWith(".part"))LanNode.cleanExpiredPartial(file,cutoff);
    }
    void sendFile(LanNode.Peer peer,Uri uri) { preparations.sendFile(peer,uri); }
    boolean sendKeyboardImage(LanNode.Peer peer,Uri uri,String mime,Runnable release) {
        return preparations.sendKeyboardImage(peer,uri,mime,release);
    }
    void sendFiles(LanNode.Peer peer,List<Uri> uris) { preparations.sendFiles(peer,uris); }
    void sendFolder(LanNode.Peer peer,Uri tree) { preparations.sendFolder(peer,tree); }
    File receivedFile(LanNode.Peer peer,long packet,Protocol.Attachment file) {
        return receivedFile(peer.id(),packet,file);
    }
    File receivedFile(String peer,long packet,Protocol.Attachment file) {
        try {
            byte[] digest=MessageDigest.getInstance("SHA-256").digest((peer+"/"+packet+"/"+file.id+"/"+file.name+"/"+file.size).getBytes(StandardCharsets.UTF_8));
            StringBuilder key=new StringBuilder(); for(byte b:digest) key.append(String.format(Locale.ROOT,"%02x",b&255));
            return new File(new File(getFilesDir(),"received"),key.toString());
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
    void receive(LanNode.Peer peer,long packet,Protocol.Attachment file) { receives.receive(peer,packet,file,false); }
    private boolean reserveDeletion(File local) {
        ReceiveRequest pending=waiting.get(local.getName());
        FileProgress progress=pending==null?null:progress(pending.peer.id(),pending.packet,pending.file.id,false);
        return (progress==null||!progress.state.equals("排队中"))&&receivedFileOperations.add(local);
    }
    void deleteReceivedFile(LanNode.Peer peer,long packet,Protocol.Attachment file) {
        if(stopped||disconnecting){showError("文件服务已停止，请重新连接");return;}
        File local=receivedFile(peer,packet,file);
        if(!reserveDeletion(local)){showError("此文件正在接收或处理，请完成后再删除");return;}
        queue(()->{
            try {
                if(stopped||disconnecting)return;
                storage.delete(local);
                store.transfer(fileKey(peer.id(),packet,file.id,false),peer.id(),packet,0,"本机文件已删除");
                main.post(()->{if(!stopped){waiting.remove(local.getName());fileProgress(peer.id(),packet,file.id,false,0,"本机文件已删除",null);if(!busy())transferStatus="文件已删除，消息记录保留";changed();}});
            } catch(IOException e){fail(e);}
            finally {main.post(()->{receivedFileOperations.remove(local);drainReceives();});}
        });
    }
    static final class BatchFileDeleteResult {
        final int deleted, skippedDeleted, unreceived, skippedBusy;
        BatchFileDeleteResult(int deleted,int skippedDeleted,int unreceived,int skippedBusy) {
            this.deleted=deleted;this.skippedDeleted=skippedDeleted;this.unreceived=unreceived;this.skippedBusy=skippedBusy;
        }
    }
    void deleteReceivedFiles(String peer,List<LanNode.Message> messages,Consumer<BatchFileDeleteResult> done) {
        if(stopped||disconnecting){showError("文件服务已停止，请重新连接");return;}
        List<LanNode.Message> selected=new ArrayList<>();
        for(LanNode.Message message:messages)if(!message.outgoing&&!message.files.isEmpty())selected.add(message.copy());
        Set<File> reserved=new HashSet<>(),skipped=new HashSet<>();
        for(LanNode.Message message:selected)for(Protocol.Attachment file:message.files) {
            File local=receivedFile(peer,message.number,file);
            if(reserved.contains(local)||skipped.contains(local))continue;
            if(reserveDeletion(local))reserved.add(local);else skipped.add(local);
        }
        Map<String,FileProgress> progressSnapshot=new HashMap<>(fileProgress);
        queue(()->{
            List<ChatStore.FileTask> removed=new ArrayList<>();BatchFileDeleteResult result=null;
            try {
                if(stopped||disconnecting)return;
                List<LanNode.Message> storedMessages=new ArrayList<>();Set<String> storedTransfers=new HashSet<>();
                // 删除与历史更新在同一 I/O 队列，接收仍在 transferWorker 独立运行。
                for(LanNode.Message message:selected) {
                    LanNode.Message stored=store.findMessage(peer,message.number,false);
                    if(stored!=null)storedMessages.add(stored);
                }
                for(ChatStore.TransferState stored:store.transfers(peer,0))if(wasStored(stored.state))storedTransfers.add(stored.key);
                Set<String> seen=new HashSet<>();int deleted=0,skippedDeleted=0,unreceived=0;
                for(LanNode.Message message:storedMessages)for(Protocol.Attachment file:message.files) {
                    String key=fileKey(peer,message.number,file.id,false);
                    if(!seen.add(key))continue;
                    File target=receivedFile(peer,message.number,file);
                    if(!reserved.contains(target))continue;
                    if(stopped||disconnecting)return;
                    if(storage.exists(target)) {
                        storage.delete(target);deleted++;
                    } else {
                        if(storage.saved(target)!=null)throw new IOException("保存目录授权已失效，文件未删除，请重新授权后重试");
                        FileProgress previous=progressSnapshot.get(key);
                        if(!wasStored(message.state)&&!storedTransfers.contains(key)&&(previous==null||!wasStored(previous.state))) {
                            unreceived++;continue;
                        }
                        skippedDeleted++;
                    }
                    removed.add(new ChatStore.FileTask(peer,message,file));
                    store.transfer(key,peer,message.number,0,"本机文件已删除");
                }
                result=new BatchFileDeleteResult(deleted,skippedDeleted,unreceived,skipped.size());
            } catch(IOException e){fail(e);}
            finally {
                BatchFileDeleteResult completed=result;
                main.post(()->{
                    try {
                        if(stopped)return;
                        for(ChatStore.FileTask item:removed){
                            waiting.remove(receivedFile(peer,item.message.number,item.file).getName());
                            fileProgress(peer,item.message.number,item.file.id,false,0,"本机文件已删除",null);
                        }
                        changed();notifyTransfers.run();
                        if(completed!=null)done.accept(completed);
                    } finally {
                        receivedFileOperations.removeAll(reserved);
                        drainReceives();
                    }
                });
            }
        });
    }
    void deleteGuestFile(File guestFile) {
        if(stopped||disconnecting){showError("文件服务已停止，请重新连接");return;}
        if(!reserveDeletion(guestFile)){showError("此文件正在处理，请完成后再删除");return;}
        queue(()->{
            try {
                if(stopped||disconnecting)return;
                if(!getSharedPreferences("guest_received",MODE_PRIVATE).contains(guestFile.getName()))throw new IOException("文件尚未完成保存，请完成后再删除");
                storage.delete(guestFile);
                main.post(()->{if(!stopped){if(!busy())transferStatus="文件已删除，接收记录保留";changed();notifyTransfers.run();}});
            } catch(IOException e){fail(e);}
            finally {main.post(()->receivedFileOperations.remove(guestFile));}
        });
    }
    void reject(LanNode.Peer peer,long packet) { receives.reject(peer,packet); }
    void reject(LanNode.Peer peer,long packet,int fileId) { receives.reject(peer,packet,fileId); }
    private void deleteIncomingPartials(LanNode.Peer peer,LanNode.Message message) throws IOException {
        if(message.outgoing)return;
        for(Protocol.Attachment file:message.files) {
            File target=receivedFile(peer,message.number,file);
            if(!storage.exists(target))LanNode.discardPartial(peer,message.number,file,target);
        }
    }
    void offerCanceled(LanNode.Peer peer,long packet) { receives.offerCanceled(peer,packet); }
    void copy(InputStream input,OutputStream output,LanNode.Transfer task,long limit,String limitError) throws IOException {
        copy(input,output,task,limit,limitError,null);
    }
    void copy(InputStream input,OutputStream output,LanNode.Transfer task,long limit,String limitError,Consumer<Long> progress) throws IOException {
        if(input==null) throw new IOException("无法读取所选文件"); byte[] buffer=new byte[65536]; long total=0; int count;
        task.attachInput(input);
        try {
        long last=System.nanoTime();if(progress!=null)progress.accept(0L);
        while(true) {
            checkTransfer(task);
            count=input.read(buffer);
            checkTransfer(task);
            if(count==-1) break;
            if(count>limit-total) throw new IOException(limitError);
            total+=count;
            output.write(buffer,0,count);
            if(progress!=null&&System.nanoTime()-last>=TimeUnit.MILLISECONDS.toNanos(100)){progress.accept(total);last=System.nanoTime();}
        }
        if(progress!=null)progress.accept(total);
        } finally {task.detachInput(input);}
    }
    /** 当前登记且真实存在的接收文件；旧版双份数据按一个文件统计，字节数包含两份。 */
    static class Usage {
        final int files, guestFiles; final long bytes;
        int skipped;
        Usage(int files,long bytes,int guestFiles) { this.files=files; this.bytes=bytes; this.guestFiles=guestFiles; }
    }
    static final class ReceivedReview extends Usage {
        final Map<File,String> locations;
        ReceivedReview(Map<File,String> locations,long bytes,int guests) {
            super(locations.size(),bytes,guests);this.locations=Collections.unmodifiableMap(locations);
        }
    }
    ReceivedReview receivedUsage() throws IOException {
        Map<File,String> locations=new LinkedHashMap<>();int guestFiles=0;long bytes=0;
        SharedPreferences guests=getSharedPreferences("guest_received",MODE_PRIVATE);
        for(File file:storage.receivedFiles())if(storage.exists(file)) {
            bytes+=storage.bytes(file);locations.put(file,storage.cleanupVersion(file));
            if(file.getName().matches("[a-f0-9]{64}")&&guests.contains(file.getName()))guestFiles++;
        }
        return new ReceivedReview(locations,bytes,guestFiles);
    }
    void reviewReceivedFiles(Consumer<ReceivedReview> done,Consumer<String> error) {
        queue(()->{
            try { ReceivedReview review=receivedUsage();main.post(()->done.accept(review)); }
            catch(IOException|RuntimeException failure){main.post(()->error.accept("无法统计已接收文件："+failure.getMessage()));}
        });
    }
    void migrateReceivedFiles(Consumer<Usage> done) {
        if(busy()){showError("请先完成或取消文件任务");return;}
        android.net.Uri destination=storage.tree();
        queue(()->{
            try {
                Map<File,Protocol.Attachment> files=new LinkedHashMap<>();
                for(ChatStore.FileTask row:store.fileTasks())if(!row.message.outgoing)
                    files.put(receivedFile(row.peer,row.message.number,row.file),row.file);
                SharedPreferences guests=getSharedPreferences("guest_received",MODE_PRIVATE);
                for(File file:storage.receivedFiles())if(file.isFile()&&!Files.isSymbolicLink(file.toPath())) {
                    if(files.containsKey(file))continue;
                    String name=guests.getString(file.getName(),storage.originalName(file));
                    if(!Protocol.safeName(name))name=file.getName()+".bin";
                    Protocol.Attachment attachment=new Protocol.Attachment(0,name,file.length(),0);
                    attachment.relativePath=storage.relativePath(file);
                    String metadata=guests.getString("meta:"+file.getName(),"");
                    if(!metadata.isEmpty())attachment.relativePath=new org.json.JSONObject(metadata).optString("relativePath",null);
                    files.put(file,attachment);
                }
                files.entrySet().removeIf(entry->!entry.getKey().isFile());
                main.post(()->saveReceivedFiles(files,destination,done));
            }catch(IOException|RuntimeException|org.json.JSONException failure){showError("无法读取待迁移文件："+failure.getMessage());}
        });
    }
    void saveReceivedFiles(Map<File,Protocol.Attachment> files,Consumer<Usage> done) {
        saveReceivedFiles(files,storage.tree(),done);
    }
    private void saveReceivedFiles(Map<File,Protocol.Attachment> files,android.net.Uri destination,Consumer<Usage> done) {
        if(busy()){showError("请先完成或取消文件任务");return;}
        transferJob(task->{
            int moved=0,skipped=0;long bytes=0;
            for(Map.Entry<File,Protocol.Attachment> entry:files.entrySet()) {
                File file=entry.getKey();checkTransfer(task);
                if(!receivedFileOperations.add(file)){skipped++;continue;}
                try {
                    if(!file.isFile()||Files.isSymbolicLink(file.toPath())){skipped++;continue;}
                    Protocol.Attachment attachment=entry.getValue();long length=file.length();
                    android.net.Uri saved=storage.save(file,attachment.name,attachment.relativePath,task,destination);
                    String localName=file.getName();
                    main.post(()->{if(!stopped)for(FileProgress progress:fileProgress.values())
                        if(progress.openUri!=null&&(getPackageName()+".received").equals(progress.openUri.getAuthority())
                                &&!progress.openUri.getPathSegments().isEmpty()&&localName.equals(progress.openUri.getPathSegments().get(0)))progress.openUri=saved;
                    });
                    moved++;bytes+=length;
                }finally{receivedFileOperations.remove(file);}
            }
            Usage result=new Usage(moved,bytes,0);result.skipped=skipped;
            main.post(()->{if(!stopped){
                changed();notifyTransfers.run();done.accept(result);
            }});
        },()->{main.post(()->{if(!stopped){changed();notifyTransfers.run();}});},"","迁移已取消，未完成的文件保留在应用内");
    }
    void clearFiles(ReceivedReview review,Consumer<Usage> done) {
        if(busy()) { showError("请先完成或取消文件任务"); return; }
        transferJob(task->{
            Set<File> deleted=new HashSet<>();int guestFiles=0,skipped=0;long bytes=0;Usage result=null;
            SharedPreferences guests=getSharedPreferences("guest_received",MODE_PRIVATE);
            try {
                for(Map.Entry<File,String> entry:review.locations.entrySet()) {
                    File file=entry.getKey();
                    checkTransfer(task);if(!receivedFileOperations.add(file))continue;
                    try {
                        long length=storage.bytes(file);
                        if(!storage.deleteReviewed(file,entry.getValue(),task)){skipped++;continue;}
                        deleted.add(file);bytes+=length;
                        if(file.getName().matches("[a-f0-9]{64}")&&guests.contains(file.getName()))guestFiles++;
                    } finally {receivedFileOperations.remove(file);}
                }
                checkTransfer(task);result=new Usage(deleted.size(),bytes,guestFiles);result.skipped=skipped;
            } finally {
                Usage completed=result;
                // 部分文件删除后再取消或失败，也必须刷新那些已经删除的附件；数据库仍只在 I/O 队列访问。
                queue(()->{List<ChatStore.FileTask> rows=store.fileTasks();
                    main.post(()->{if(stopped)return;
                        for(File file:deleted)waiting.remove(file.getName());
                        for(ChatStore.FileTask row:rows)if(!row.message.outgoing
                            &&deleted.contains(receivedFile(row.peer,row.message.number,row.file)))fileProgress(row.peer,row.message.number,row.file.id,false,0,"本机文件已删除",
                            null);
                        changed();notifyTransfers.run();if(completed!=null&&!task.isCancelled())done.accept(completed);
                    });
                });
            }
        },()->{},"","已取消，可重新操作");
    }
    void clearOffers(Consumer<Usage> done) {
        transferJob(task->{
            LanNode current=node; if(current!=null) current.revokeOffers();
            File[] folders=directory("offers").listFiles(); if(folders==null) throw new IOException("无法读取发送缓存");
            int count=0; long bytes=0;
            for(File folder:folders) {
                checkTransfer(task);
                if(folder.isDirectory()) {
                    File[] files=folder.listFiles(); if(files==null) throw new IOException("无法读取发送缓存");
                    for(File file:files) { checkTransfer(task); if(!file.isFile()) continue; long length=file.length(); if(Files.deleteIfExists(file.toPath())) { count++; bytes+=length; } }
                }
                checkTransfer(task);
                Files.deleteIfExists(folder.toPath());
            }
            Usage result=new Usage(count,bytes,0); main.post(()->{ if(!stopped) done.accept(result); });
        },()->{},"","已取消，可重新操作");
    }
    void fail(Exception e) { diagnostics.record(Diagnostics.Event.Error);showError(e.getMessage()==null?e.getClass().getSimpleName():e.getMessage()); }
    void showError(String text) { main.post(()->{ for(Observer o:new ArrayList<>(observers)) o.error(text); }); }
    @Override public void onDestroy() {
        main.removeCallbacks(delayedAutoRetry);
        receives.networkReset();
        clipboardSync.close();clipboardInbox.clear();
        shizukuClipboard.close();
        if(instance==this)instance=null;
        stopGuest();
        cancelQueuedTransfers();
        closeGateways();securityConfirmation=null;
        closeSharing();
        diagnostics.record(Diagnostics.Event.Stopped);
        synchronized(connectionLock) {
            stopped=true; connectionEpoch++; connecting=false; disconnecting=true;networkReady=false;
            LanNode old=node; node=null;
            // 文档 I/O 可能仍在等待，监听端口不能跟着排队，否则新服务会撞上旧服务的 2425。
            if(old!=null)old.stopListening();
            LanNode starting=startingNode;startingNode=null;
            if(starting!=null)starting.stopListening();
            // 先使全部旧任务失效，再在队列末尾关闭节点/数据库；不能先读取 null 再让排队任务打开端口。
            io.execute(()->{ try { if(old!=null) old.close(); } finally { try { store.recoverPending(); } finally { store.close();historyMirror.close(); } } }); io.shutdown();
        }
        waiting.clear(); cancelTransfer();
        releaseNetwork(); main.removeCallbacks(notifyChanges); main.removeCallbacks(notifyTransfers); observers.clear(); retries.shutdownNow();textRetries.shutdownNow();transferWorker.shutdownNow();receiveWorker.shutdownNow();discovery.shutdownNow();archive.shutdownNow();toolTasks.shutdownNow();guestTasks.shutdownNow();guestCleanup.shutdown();
        // shutdownNow 会丢弃尚未执行的复制任务，它们不会进入 finally；销毁时也需归还 IME 授权。
        Runnable cleanup=transferCleanup; if(cleanup!=null) cleanup.run();
        super.onDestroy();
    }
}
