package org.feiqlight.android;

import android.app.*;
import android.content.*;
import android.net.*;
import android.net.wifi.WifiManager;
import android.os.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.*;
import java.util.stream.Collectors;
import org.feiqlight.android.core.*;

public final class ChatService extends Service {
    private static volatile ChatService instance;

    static int phoneRemotePort() throws IOException {
        ChatService current = instance;
        if (current == null) throw new IOException("请先连接局域网，再开启手机远控");
        return PhoneRemoteAccess.portFor(current.requireNode().port());
    }

    public interface Observer {
        void changed();
        void error(String text);
        default void transfersChanged() { changed(); }
        default void sent(String peer) { }
        default void preparationAdded(String peer) { }
        default boolean foreground() { return false; }
    }

    public final class LocalBinder extends Binder {
        ChatService service() { return ChatService.this; }
    }

    static final class QueuedTransfer {
        final Runnable start, cleanup;
        final SendPreparationQueue.Preparation preparation;
        QueuedTransfer(Runnable start, Runnable cleanup) { this(start, cleanup, null); }
        QueuedTransfer(Runnable start, Runnable cleanup, SendPreparationQueue.Preparation preparation) {
            this.start = start;
            this.cleanup = cleanup;
            this.preparation = preparation;
        }
    }

    static final class ReceiveRequest {
        final LanNode.Peer peer;
        final long packet;
        final Protocol.Attachment file;
        volatile boolean offerCanceled, rejected, rejectWholeOffer, connectionInterrupted, cancelRequested;
        boolean autoRetry;
        Runnable afterReject;
        volatile LanNode.Transfer task;
        ReceiveRequest(LanNode.Peer peer, long packet, Protocol.Attachment file) {
            this.peer = peer;
            this.packet = packet;
            this.file = file;
        }
    }

    static final class AutoRetryAttempt {
        final String token;
        int count;
        long next;

        AutoRetryAttempt(String token) { this.token = token; }
    }

    interface GuestFactory {
        GuestTransfer create(
                List<LanNode.Source> sources, Map<String, String> relatives,
                boolean upload, LanNetwork route, boolean text) throws IOException;
    }

    interface SharedFactory {
        SharedFiles create(List<Uri> tree, int port) throws IOException;
    }

    static final class FileProgress {
        final int percent;
        final String state;
        final LanNode.Transfer task;
        Uri openUri;
        final double bytesPerSecond;
        final boolean live;
        FileProgress(int percent, String state, LanNode.Transfer task) { this(percent, state, 0, task, false); }
        FileProgress(int percent, String state, double bytesPerSecond, LanNode.Transfer task) {
            this(percent, state, bytesPerSecond, task, true);
        }
        private FileProgress(int percent, String state, double bytesPerSecond, LanNode.Transfer task, boolean live) {
            this.percent = percent;
            this.state = state;
            this.bytesPerSecond = bytesPerSecond;
            this.task = task;
            this.live = live;
        }
    }

    static final class ChatPage {
        final List<LanNode.Message> rows;
        final Map<String, Uri> files = new HashMap<>();
        final Set<String> unavailable = new HashSet<>();
        final Map<String, int[]> media = new HashMap<>();
        final Map<String, FileProgress> progress;
        ChatPage(List<LanNode.Message> rows, Map<String, FileProgress> progress) {
            this.rows = rows;
            this.progress = progress;
        }
    }

    static final class BrowsePage {
        final ChatStore.HistoryPage history;
        final ChatPage snapshot;
        BrowsePage(ChatStore.HistoryPage history, ChatPage snapshot) {
            this.history = history;
            this.snapshot = snapshot;
        }
    }

    static final class BatchFileDeleteResult {
        final int deleted, skippedDeleted, unreceived, skippedBusy;
        BatchFileDeleteResult(int deleted, int skippedDeleted, int unreceived, int skippedBusy) {
            this.deleted = deleted;
            this.skippedDeleted = skippedDeleted;
            this.unreceived = unreceived;
            this.skippedBusy = skippedBusy;
        }
    }

    /** 当前登记且真实存在的接收文件；旧版双份数据按一个文件统计，字节数包含两份。 */
    static class Usage {
        final int files, guestFiles;
        final long bytes;
        int skipped;
        Usage(int files, long bytes, int guestFiles) {
            this.files = files;
            this.bytes = bytes;
            this.guestFiles = guestFiles;
        }
    }

    static final class ReceivedReview extends Usage {
        final Map<File, String> locations;
        ReceivedReview(Map<File, String> locations, long bytes, int guests) {
            super(locations.size(), bytes, guests);
            this.locations = Collections.unmodifiableMap(locations);
        }
    }

    interface Throwing {
        void run(LanNode.Transfer task) throws Exception;
    }

    final Handler main = new Handler(Looper.getMainLooper());
    final ClipboardInbox clipboardInbox = new ClipboardInbox(this);
    final ClipboardSync clipboardSync = new ClipboardSync(this);
    final ShizukuClipboard shizukuClipboard = new ShizukuClipboard(this);
    final ScreenshotSync screenshotSync = new ScreenshotSync(this);
    final HistoryMirror historyMirror = new HistoryMirror(this);
    final AutoRetryCoordinator autoRetry = new AutoRetryCoordinator(this);
    final GuestToolsHost guestHost = new GuestToolsHost(this);
    volatile GuestTransfer guestTransfer;
    final ReceivedFilesManager receivedFiles = new ReceivedFilesManager(this);
    final StorageMaintenance storageMaintenance = new StorageMaintenance(this);
    final ServiceConnectionHost connections = new ServiceConnectionHost(this);
    final TransferCoordinator transfers = new TransferCoordinator(this);

    final ExecutorService io = Executors.newSingleThreadExecutor();
    final ExecutorService discovery = Executors.newSingleThreadExecutor();
    final ExecutorService toolTasks = Executors.newFixedThreadPool(2);
    final ExecutorService guestTasks = Executors.newSingleThreadExecutor();
    final ExecutorService guestCleanup = Executors.newSingleThreadExecutor();
    final ExecutorService archive = Executors.newSingleThreadExecutor();
    final AtomicBoolean refreshQueued = new AtomicBoolean();
    final AtomicBoolean refreshAgain = new AtomicBoolean();
    private final AtomicBoolean publishQueued = new AtomicBoolean();
    final ExecutorService transferWorker = Executors.newSingleThreadExecutor();
    final ExecutorService receiveWorker = Executors.newFixedThreadPool(6);
    final ExecutorService retries = Executors.newSingleThreadExecutor();
    final ExecutorService textRetries = Executors.newSingleThreadExecutor();
    final Set<String> retrying = ConcurrentHashMap.newKeySet();
    final AtomicBoolean busy = new AtomicBoolean();
    // 接收、转发读取与本机删除只互斥同一文件；删除不占用整个传输通道。
    final Set<File> receivedFileOperations = ConcurrentHashMap.newKeySet();
    private final ArrayDeque<QueuedTransfer> queuedTransfers = new ArrayDeque<>();
    final SendPreparationQueue preparations = new SendPreparationQueue(this, queuedTransfers);
    final Set<Observer> observers = new HashSet<>();
    private final LocalBinder binder = new LocalBinder();
    ChatStore store;
    ReceivedStorage storage;
    final LinkedHashMap<String, ReceiveRequest> waiting = new LinkedHashMap<>();
    final ReceiveScheduler receives = new ReceiveScheduler(this, waiting);
    final LinkedHashMap<String, AutoRetryAttempt> autoRetriedReceives = new LinkedHashMap<>();
    final LinkedHashMap<String, AutoRetryAttempt> autoRetriedSends = new LinkedHashMap<>();
    final LinkedHashMap<String, Boolean> canceledIncomingOffers = new LinkedHashMap<>();
    volatile boolean disconnecting;
    volatile LanNode node;
    volatile LanNode startingNode;
    volatile LanNetwork lanNetwork;
    volatile SecureIdentity.Confirmation securityConfirmation;
    GuestFactory guestFactory = (sources, relatives, upload, route, text) ->
            new GuestTransfer(this, sources, relatives, upload, false, route, text);
    SharedFactory sharedFactory = (tree, port) -> new SharedFiles(this, tree, port, false, lanNetwork);
    int connectedPort;
    volatile boolean stopped;
    volatile boolean connecting;
    final Object connectionLock = new Object();
    volatile long connectionEpoch;
    // 工厂不接受外部 Intent 参数；回归测试可替换为真实回环节点，避免接触用户局域网。
    BiFunction<SharedPreferences, LanNode.Listener, LanNode> connectionFactory = (prefs, listener) ->
            new LanNode(
                    prefs.getInt("port", 2425),
                    false,
                    prefs.getString("login", ""),
                    "Android",
                    prefs.getString("name", Build.MODEL),
                    prefs.getString("group", "我的局域网"),
                    listener);
    Function<ConnectivityManager, LanNetwork> networkFactory = LanNetwork::new;
    volatile String activePeer = "";
    private final Map<String, LanNode.Message> replyTargets = new ConcurrentHashMap<>();
    volatile LanNode.Transfer transfer;
    final Map<String, ReceiveRequest> activeReceives = new ConcurrentHashMap<>();
    volatile Runnable transferCleanup;
    final AtomicLong transferEpoch = new AtomicLong();
    Diagnostics diagnostics;
    WifiManager.MulticastLock multicast;
    WifiManager.WifiLock wifiLock;
    PowerManager.WakeLock cpuLock;
    ConnectivityManager connectivity;
    ConnectivityManager.NetworkCallback callback;
    BroadcastReceiver tetherReceiver;
    List<ChatStore.Conversation> conversations = new ArrayList<>();
    String status = "未连接";
    String transferStatus = "";
    volatile String transferOutcome = "";
    final LinkedHashMap<String, FileProgress> fileProgress = new LinkedHashMap<>();
    final Map<String, FileProgress> replayProgress = new HashMap<>();
    final Map<String, Boolean> outgoingExists = Collections.synchronizedMap(
            new LinkedHashMap<String, Boolean>(128, .75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> entry) {
                    return size() > LanNode.MAX_FILE_LIMIT;
                }
            });
    boolean transferNotificationQueued;
    final Runnable notifyTransfers = () -> {
        transferNotificationQueued = false;
        for (Observer observer : new ArrayList<>(observers)) observer.transfersChanged();
    };
    // 曾保存后又删除本机文件、正在重新接收的附件；持久化后重启、暂停续传期间邀请失效也能恢复删除态。
    final Set<String> receivedBefore = ConcurrentHashMap.newKeySet();
    private boolean notificationQueued;
    boolean networkReady;
    private final Runnable notifyChanges = () -> {
        notificationQueued = false;
        for (Observer observer : new ArrayList<>(observers)) observer.changed();
    };
    final ChatPageResolver chatPages = new ChatPageResolver(this);

    LanNetwork lanNetwork() { return lanNetwork; }
    long connectionEpoch() { return connectionEpoch; }
    int connectedPort() { return connectedPort; }
    boolean clipboardForeground() { return observers.stream().anyMatch(Observer::foreground); }
    int queuedTransfers() { return queuedTransfers.size(); }
    void cancelQueuedTransfers() {
        preparations.cancelQueued();
        changed();
    }
    List<SendPreparationQueue.Preparation> preparing(String peer) { return preparations.forPeer(peer); }
    void cancelPreparation(String id) { preparations.cancel(id); }
    void preparationAdded(String peer) {
        for (Observer observer : new ArrayList<>(observers)) observer.preparationAdded(peer);
        changed();
    }
    void clipboardSettingsChanged() {
        LanNode current = node;
        if (current != null) {
            current.allowClipboardPush = getSharedPreferences("settings", 0)
                    .getBoolean("allow_lan_clipboard_push", false);
        }
        if (current == null || !current.allowClipboardPush) clipboardInbox.clear();
    }
    void pushClipboard(LanNode.Peer peer, String text) { guestHost.pushClipboard(peer, text); }
    void connectionCode(Consumer<String> ready) { guestHost.connectionCode(ready); }
    void pairCode(String code) { guestHost.pairCode(code); }
    void enableClipboardSync(LanNode.Peer peer, Runnable ready, Consumer<String> failed) {
        guestHost.enableClipboardSync(peer, ready, failed);
    }
    void openTool(LanNode.Peer peer, int port, String mode, boolean phone, Consumer<Intent> ready) {
        guestHost.openTool(peer, port, mode, phone, ready);
    }
    List<String> localAddresses() throws IOException { return guestHost.localAddresses(); }
    void forgetSecurity(LanNode.Peer peer) { guestHost.forgetSecurity(peer); }
    GuestTransfer guestTransfer() { return guestHost.guestTransfer(); }
    void stopGuest() { guestHost.stopGuest(); }
    void startGuest(List<Uri> files, boolean upload, Consumer<Boolean> done) {
        guestHost.startGuest(files, upload, false, done);
    }
    void startGuest(List<Uri> files, boolean upload, boolean text, Consumer<Boolean> done) {
        guestHost.startGuest(files, upload, text, done);
    }
    SharedFiles sharedFiles() { return guestHost.sharedFiles(); }
    void stopSharing() { guestHost.stopSharing(); }
    void restoreSharing() { guestHost.restoreSharing(); }
    void shareFolder(Uri tree, Consumer<Boolean> done) { guestHost.shareFolder(tree, done); }
    void removeSharedFolder(Uri tree, Consumer<Boolean> done) { guestHost.removeSharedFolder(tree, done); }
    void shareFolders(List<Uri> folders, Consumer<Boolean> done) { guestHost.shareFolders(folders, done); }

    static Intent toolIntent(Context context, Uri url, String peerId, String mode, boolean phone) {
        if ("share".equals(mode)) {
            return new Intent(Intent.ACTION_VIEW, url)
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                    .putExtra("peer_id", peerId)
                    .putExtra("tool_mode", mode);
        }
        return new Intent(context, RemoteActivity.class)
                .setData(url)
                .putExtra("phone", phone)
                .putExtra("peer_id", peerId)
                .putExtra("tool_mode", mode);
    }

    boolean incomingOfferCanceled(String peer, long packet) {
        synchronized (canceledIncomingOffers) {
            return canceledIncomingOffers.containsKey(peer + ":" + packet);
        }
    }
    boolean incomingOfferCanceled(String peer, long packet, long file) {
        synchronized (canceledIncomingOffers) {
            return canceledIncomingOffers.containsKey(peer + ":" + packet)
                    || canceledIncomingOffers.containsKey(peer + ":" + packet + ":" + file);
        }
    }
    static int concurrentReceiveLimit(SharedPreferences prefs) {
        int value = prefs.getInt("concurrent_receive_limit", 3);
        return value >= 1 && value <= 6 ? value : 3;
    }
    int concurrentReceiveLimit() { return concurrentReceiveLimit(getSharedPreferences("settings", MODE_PRIVATE)); }
    long receiveEpoch() { return connectionEpoch; }
    boolean receiveCurrent(long epoch) { return currentConnection(epoch) && !disconnecting; }
    boolean currentConnection(long epoch) { return !stopped && epoch == connectionEpoch; }
    LanNode.Message replyTarget(String peer) { return replyTargets.get(peer); }
    void setReply(String peer, LanNode.Message message) {
        if (message == null) replyTargets.remove(peer);
        else replyTargets.put(peer, message.copy());
        changed();
    }
    void clearReply(String peer, LanNode.Message expected) {
        if (expected != null) replyTargets.remove(peer, expected);
    }
    void findMessage(String peer, long packet, boolean outgoing, Consumer<LanNode.Message> done) {
        queue(() -> {
            LanNode.Message message = store.findMessage(peer, packet, outgoing);
            main.post(() -> done.accept(message));
        });
    }
    static String fileKey(String peer, long packet, long file, boolean outgoing) {
        return peer + "/" + packet + "/" + file + "/" + outgoing;
    }
    void rememberReceivedBefore(String key, boolean value) {
        if (!(value ? receivedBefore.add(key) : receivedBefore.remove(key))) return;
        SharedPreferences.Editor editor = getSharedPreferences("received_before", MODE_PRIVATE).edit();
        if (value) editor.putBoolean(key, true);
        else editor.remove(key);
        editor.apply();
    }
    static boolean wasStored(String state) {
        return "已保存".equals(state)
                || "本机文件已删除".equals(state)
                || (state != null && state.startsWith("已接收"));
    }
    FileProgress progress(String peer, long packet, long file, boolean outgoing) {
        String key = fileKey(peer, packet, file, outgoing);
        FileProgress replay = replayProgress.get(key);
        return replay != null ? replay : fileProgress.get(key);
    }
    void fileProgress(
            String peer, long packet, long file, boolean outgoing,
            int percent, String state, LanNode.Transfer task) {
        transfers.fileProgress(peer, packet, file, outgoing, percent, state, 0, task);
    }
    void fileProgress(
            String peer, long packet, long file, boolean outgoing,
            int percent, String state, double bytesPerSecond, LanNode.Transfer task) {
        transfers.fileProgress(peer, packet, file, outgoing, percent, state, bytesPerSecond, task);
    }
    void cancelFile(String peer, long packet, long file) { receives.cancelFile(peer, packet, file); }
    void pauseFile(String peer, long packet, long file) { receives.pauseFile(peer, packet, file); }
    void pauseAllReceives() { receives.pauseAllReceives(); }
    void pauseReceives(List<ChatStore.FileTask> items) { receives.pauseReceives(items); }
    void fileTasks(Consumer<List<ChatStore.FileTask>> result) { receivedFiles.fileTasks(result); }
    boolean offering(String peer, long packet, long file) {
        LanNode current = node;
        return current != null && current.offering(peer, packet, file);
    }
    boolean canCancelOutgoing(String peer, long packet) {
        LanNode current = node;
        return current != null && current.canCancelOutgoing(peer, packet);
    }
    boolean canCancelOutgoingFile(String peer, long packet, int fileId) {
        LanNode current = node;
        return current != null && current.canCancelOutgoingFile(peer, packet, fileId);
    }
    void cancelOutgoingFile(String peer, LanNode.Message message, int fileId, Consumer<Boolean> done) {
        transfers.cancelOutgoingFile(peer, message, fileId, done);
    }
    boolean hasUndeliveredOutgoing(String peer, LanNode.Message message) {
        if (message == null) return false;
        LanNode current = node;
        if (current == null) {
            return message.outgoing && !message.files.isEmpty() && LanNode.isUnconfirmedState(message.state);
        }
        return current.hasUndeliveredOutgoing(peer, message.number, message.state);
    }
    void cancelOutgoing(String peer, LanNode.Message message, Consumer<Boolean> done) {
        transfers.cancelOutgoing(peer, message, done);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        store = new ChatStore(this);
        store.historyChanged = historyMirror::changed;
        historyMirror.resume();
        storage = new ReceivedStorage(this);
        autoRetry.init(storage.autoRetry());
        diagnostics = new Diagnostics(this);
        receivedBefore.addAll(getSharedPreferences("received_before", MODE_PRIVATE).getAll().keySet());
        instance = this;
        BackgroundRuntime.get(this).serviceCreated(this);
        clipboardSync.start();
        shizukuClipboard.start();
        screenshotSync.start();
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(
                new NotificationChannel("connection", "局域网连接", NotificationManager.IMPORTANCE_LOW));
        manager.createNotificationChannel(
                new NotificationChannel("messages", "新消息", NotificationManager.IMPORTANCE_DEFAULT));
        io.execute(() -> {
            try {
                store.recoverPending();
                synchronized (canceledIncomingOffers) {
                    for (String key : store.incomingCancellations()) canceledIncomingOffers.put(key, true);
                }
                List<ChatStore.TransferState> saved = store.transfers(null, 2000);
                main.post(() -> {
                    for (ChatStore.TransferState item : saved) {
                        fileProgress.putIfAbsent(item.key, new FileProgress(item.percent, item.state, null));
                    }
                });
                directory("offers");
                storageMaintenance.cleanReceivedPartials();
                publish();
            } catch (Exception error) {
                fail(error);
            }
        });
    }

    @Override
    public IBinder onBind(Intent intent) { return binder; }

    static boolean shouldRestoreConnection(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("settings", MODE_PRIVATE);
        // 旧版在首次连接时生成 login；新安装没有此标记，不擅自加入局域网。
        return prefs.getBoolean("auto_connect", true)
                && prefs.getBoolean("connection_enabled", prefs.contains("login"));
    }
    boolean connectionActive() { return node != null || connecting || disconnecting; }
    boolean canDisconnect() { return node != null || connecting; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "stop".equals(intent.getAction())) {
            disconnect();
            return START_NOT_STICKY;
        }
        SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
        BackgroundRuntime background = BackgroundRuntime.get(this);
        if (intent != null && BackgroundRuntime.START.equals(intent.getAction()) && !background.accepts(intent)) {
            if (node == null && !connecting) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (intent == null && background.enabled() && !background.allowed()) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (stopped || (intent != null && "restore".equals(intent.getAction()) && !shouldRestoreConnection(this))) {
            if (node == null && !connecting) stopSelf(startId);
            return START_NOT_STICKY;
        }
        boolean keepBackground = prefs.getBoolean("keep_background", true)
                || clipboardSync.anyEnabled() || background.allowed();
        if (node != null || connecting) return keepBackground ? START_STICKY : START_NOT_STICKY;
        if (intent == null && (!keepBackground || !prefs.getBoolean("connection_enabled", false))) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        // 系统回收后可恢复用户仍开启的连接；手动断开后不能被粘性服务重新拉起。
        try {
            background.explicitConnectionStarted();
            startForeground(1, connections.notification("connection", "局域网连接", "正在连接…", true));
            connections.connect();
        } catch (IOException | RuntimeException error) {
            fail(error);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        return keepBackground ? START_STICKY : START_NOT_STICKY;
    }

    void incoming(LanNode.Peer peer, LanNode.Message message, boolean update) {
        transfers.incoming(peer, message, update, connectionEpoch);
    }
    static String replySummary(LanNode.Message message) {
        String text = message.text == null ? "" : message.text;
        if (text.trim().isEmpty()) {
            text = message.files.stream().map(file -> file.name).collect(Collectors.joining("、"));
        }
        return Protocol.prefix(MessageText.normalizeLineBreaks(text).replace('\n', ' '), 120);
    }
    void receiveSettingsChanged() {
        LanNode current = node;
        if (current != null) {
            current.setConcurrentReceiveLimit(concurrentReceiveLimit());
            current.setPendingFileLimit(SendFiles.limit(getSharedPreferences("settings", MODE_PRIVATE),
                    "pending_file_limit", 10000));
        }
        autoRetry.onSettingsChanged(storage.autoRetry());
        drainReceives();
        changed();
    }
    private static void applyProfile(LanNode target, SharedPreferences prefs) {
        ServiceConnectionHost.applyProfile(target, prefs);
    }
    void profileSettingsChanged() {
        LanNode current = node;
        if (current != null) {
            applyProfile(current, getSharedPreferences("settings", MODE_PRIVATE));
            refresh();
        }
    }
    void avatarSettingsChanged() { profileSettingsChanged(); }
    void deleteAttachmentRecord(LanNode.Peer peer, LanNode.Message message, int fileId) {
        receivedFiles.deleteAttachmentRecord(peer, message, fileId);
    }
    void deleteMessages(String peer, List<LanNode.Message> messages, Consumer<Boolean> done) {
        receivedFiles.deleteMessages(peer, messages, done);
    }
    void drainReceives() { receives.drain(); }
    void observe(Observer observer) {
        observers.add(observer);
        observer.changed();
    }
    void remove(Observer observer) { observers.remove(observer); }
    List<ChatStore.Conversation> conversations() {
        return conversations.stream().filter(c -> !c.hidden).collect(Collectors.toList());
    }
    List<ChatStore.Conversation> hiddenConversations() {
        return conversations.stream().filter(c -> c.hidden).collect(Collectors.toList());
    }
    void editConversation(String id, String note, boolean pinned) {
        if (note.length() > 64) {
            showError("备注最多 64 个字符");
            return;
        }
        queue(() -> {
            store.edit(id, note, pinned);
            publish();
        });
    }
    void removeConversation(String id, boolean clear, boolean hide, Consumer<Boolean> done) {
        receivedFiles.removeConversation(id, clear, hide, done);
    }
    boolean online() {
        LanNode current = node;
        return current != null && !connecting && current.networkAvailable();
    }
    boolean busy() { return busy.get() || !activeReceives.isEmpty(); }
    String status() { return status; }
    String contactStatus() { return connections.contactStatus(); }
    String connectionDetails() { return connections.connectionDetails(); }
    // 工作线程结束到主线程终态回调之间，不能继续显示“尚未发送”的旧准备提示。
    String transferStatus() {
        String current = busy() ? transferStatus : transferOutcome;
        return queuedTransfers.isEmpty() ? current : current + " · " + queuedTransfers.size() + " 项排队中";
    }
    void active(String peer) {
        String target = peer == null ? "" : peer;
        activePeer = target;
        if (!target.isEmpty()) {
            queue(() -> {
                store.read(target);
                publish();
            });
        }
    }
    ChatPage resolveChatPage(
            String peer, List<LanNode.Message> rows,
            Map<String, FileProgress> progress, BooleanSupplier current) {
        return chatPages.resolve(store, storage, peer, rows, progress, current);
    }
    void chatPage(
            String peer, LanNode.Message anchor, BooleanSupplier current,
            Consumer<ChatPage> result, Consumer<String> error) {
        transfers.chatPage(peer, anchor, current, result, error);
    }
    void searchHistory(
            String peer, String query, int number, ChatStore.HistoryIndex index,
            BooleanSupplier current, Consumer<ChatStore.HistoryPage> result, Consumer<String> error) {
        transfers.searchHistory(peer, query, number, index, current, result, error, 0);
    }
    void searchHistory(
            String peer, String query, int number, ChatStore.HistoryIndex index,
            BooleanSupplier current, Consumer<ChatStore.HistoryPage> result,
            Consumer<String> error, int category) {
        transfers.searchHistory(peer, query, number, index, current, result, error, category);
    }
    void browseHistory(
            String peer, int category, int page, BooleanSupplier current,
            Consumer<BrowsePage> ready, Consumer<String> error) {
        transfers.browseHistory(peer, category, page, current, ready, error, "");
    }
    void browseHistory(
            String peer, int category, int page, BooleanSupplier current,
            Consumer<BrowsePage> ready, Consumer<String> error, String query) {
        transfers.browseHistory(peer, category, page, current, ready, error, query);
    }
    void searchGlobal(
            String query, BooleanSupplier current,
            Consumer<List<ChatStore.GlobalMatch>> ready, Consumer<String> error) {
        transfers.searchGlobal(query, current, ready, error);
    }
    void changed() {
        if (!notificationQueued) {
            notificationQueued = true;
            main.postDelayed(notifyChanges, 60);
        }
    }
    void requestPublish() {
        if (stopped || !publishQueued.compareAndSet(false, true)) return;
        queue(() -> {
            publishQueued.set(false);
            publish();
        });
    }
    boolean queue(Runnable job) {
        if (stopped) return false;
        try {
            io.execute(() -> {
                try {
                    job.run();
                } catch (Exception error) {
                    fail(error);
                }
            });
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }
    void publish() { transfers.publish(); }
    private static boolean markAutoRetry(
            LinkedHashMap<String, AutoRetryAttempt> tried, String key, String token) {
        return AutoRetryCoordinator.markAutoRetry(tried, key, token);
    }
    void retryAfterTask() { autoRetry.retryAfterTask(); }
    void scheduleAutoRetry() { autoRetry.scheduleAutoRetry(); }
    void retryMessage(LanNode.Peer peer, LanNode.Message original, Consumer<Boolean> done) {
        autoRetry.retryMessage(peer, original, done);
    }
    void refresh() { connections.refresh(); }
    // 回到前台只让维护线程单播复核在线联系人，不额外广播或访问系统网络接口。
    void verifyPresence() {
        LanNode current = node;
        if (current != null && !connecting && !stopped) current.revalidate();
    }
    void probe(String address) { connections.probe(address); }
    LanNode requireNode() throws IOException {
        LanNode current = node;
        if (current == null || stopped || disconnecting) throw new IOException("请先连接局域网");
        if (!current.networkAvailable()) throw new IOException(current.networkStatus());
        return current;
    }
    void send(LanNode.Peer peer, String text, Consumer<Boolean> done) { transfers.send(peer, text, true, done); }
    void send(LanNode.Peer peer, String text, boolean fromEditor, Consumer<Boolean> done) {
        transfers.send(peer, text, fromEditor, done);
    }
    void forward(LanNode.Peer source, LanNode.Message message, LanNode.Peer target, Consumer<Boolean> done) {
        receivedFiles.forward(source, message, target, done);
    }
    synchronized void sendContent(LanNode.Peer peer, String text, List<File> files, LanNode.Message reply)
            throws IOException {
        transfers.sendContent(peer, text, files, reply);
    }
    private void connect() throws IOException { connections.connect(); }
    void disconnect() {
        try {
            BackgroundRuntime.get(this).stopIntent();
            connections.disconnect();
        } catch (IOException failure) {
            showError(failure.getMessage());
        }
    }
    void backgroundSettingsChanged() { connections.backgroundSettingsChanged(); }
    void cancelTransfer() {
        LanNode.Transfer task = transfer;
        if (task != null) task.close();
        for (ReceiveRequest request : activeReceives.values()) {
            if (request.task != null) request.task.close();
            receives.discardReceiveBatch(request);
        }
    }
    void receiveJob(ReceiveRequest request, Throwing job, Runnable finished) {
        transfers.receiveJob(request, job, finished);
    }
    boolean transferJob(Throwing job, Runnable finished, String completion, String cancellation) {
        return transfers.transferJob(job, finished, completion, cancellation, false, null);
    }
    boolean transferJob(
            Throwing job, Runnable finished, String completion, String cancellation, boolean allowQueue) {
        return transfers.transferJob(job, finished, completion, cancellation, allowQueue, null);
    }
    boolean transferJob(
            Throwing job, Runnable finished, String completion, String cancellation,
            boolean allowQueue, SendPreparationQueue.Preparation preparation) {
        return transfers.transferJob(job, finished, completion, cancellation, allowQueue, preparation);
    }
    static void checkTransfer(LanNode.Transfer task) throws IOException {
        if (task.isCancelled() || Thread.currentThread().isInterrupted()) throw new IOException("文件任务已取消");
    }
    File directory(String name) throws IOException {
        File dir = new File(getFilesDir(), name);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("无法创建应用文件目录");
        return dir;
    }
    void cleanStaging() throws IOException {
        storageMaintenance.cleanStaging(node);
        storageMaintenance.cleanReceivedPartials();
    }
    void sendFile(LanNode.Peer peer, Uri uri) { preparations.sendFile(peer, uri); }
    boolean sendKeyboardImage(LanNode.Peer peer, Uri uri, String mime, Runnable release) {
        return preparations.sendKeyboardImage(peer, uri, mime, release);
    }
    void sendFiles(LanNode.Peer peer, List<Uri> uris) { preparations.sendFiles(peer, uris); }
    void sendFolder(LanNode.Peer peer, Uri tree) { preparations.sendFolder(peer, tree); }
    File receivedFile(LanNode.Peer peer, long packet, Protocol.Attachment file) {
        return receivedFile(peer.id(), packet, file);
    }
    File receivedFile(String peer, long packet, Protocol.Attachment file) {
        try {
            String raw = peer + "/" + packet + "/" + file.id + "/" + file.name + "/" + file.size;
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder key = new StringBuilder();
            for (byte b : digest) key.append(String.format(Locale.ROOT, "%02x", b & 255));
            return new File(new File(getFilesDir(), "received"), key.toString());
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }
    void receive(LanNode.Peer peer, long packet, Protocol.Attachment file) {
        receives.receive(peer, packet, file, false);
    }
    void deleteReceivedFile(LanNode.Peer peer, long packet, Protocol.Attachment file) {
        receivedFiles.deleteReceivedFile(peer, packet, file);
    }
    void deleteReceivedFiles(
            String peer, List<LanNode.Message> messages, Consumer<BatchFileDeleteResult> done) {
        receivedFiles.deleteReceivedFiles(peer, messages, done);
    }
    void deleteGuestFile(File guestFile) { receivedFiles.deleteGuestFile(guestFile); }
    void reject(LanNode.Peer peer, long packet) { receives.reject(peer, packet); }
    void reject(LanNode.Peer peer, long packet, int fileId) { receives.reject(peer, packet, fileId); }
    void offerCanceled(LanNode.Peer peer, long packet) { receives.offerCanceled(peer, packet); }
    void copy(InputStream input, OutputStream output, LanNode.Transfer task, long limit, String limitError)
            throws IOException {
        transfers.copy(input, output, task, limit, limitError, null);
    }
    void copy(
            InputStream input, OutputStream output, LanNode.Transfer task,
            long limit, String limitError, Consumer<Long> progress) throws IOException {
        transfers.copy(input, output, task, limit, limitError, progress);
    }
    ReceivedReview receivedUsage() throws IOException { return storageMaintenance.receivedUsage(); }
    void reviewReceivedFiles(Consumer<ReceivedReview> done, Consumer<String> error) {
        storageMaintenance.reviewReceivedFiles(done, error);
    }
    void migrateReceivedFiles(Consumer<Usage> done) { storageMaintenance.migrateReceivedFiles(done); }
    void saveReceivedFiles(Map<File, Protocol.Attachment> files, Consumer<Usage> done) {
        storageMaintenance.saveReceivedFiles(files, storage.tree(), done);
    }
    void clearFiles(ReceivedReview review, Consumer<Usage> done) { storageMaintenance.clearFiles(review, done); }
    void clearOffers(Consumer<Usage> done) { storageMaintenance.clearOffers(done); }
    void fail(Exception error) {
        diagnostics.record(Diagnostics.Event.Error);
        showError(error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
    }
    void showError(String text) {
        main.post(() -> { for (Observer observer : new ArrayList<>(observers)) observer.error(text); });
    }

    @Override
    public void onDestroy() {
        BackgroundRuntime.get(this).serviceDestroyed(this);
        autoRetry.close();
        receives.networkReset();
        clipboardSync.close();
        clipboardInbox.clear();
        shizukuClipboard.close();
        screenshotSync.close();
        if (instance == this) instance = null;
        guestHost.stopGuest();
        cancelQueuedTransfers();
        guestHost.closeGateways();
        securityConfirmation = null;
        guestHost.closeSharing();
        diagnostics.record(Diagnostics.Event.Stopped);
        synchronized (connectionLock) {
            stopped = true;
            connectionEpoch++;
            connecting = false;
            disconnecting = true;
            networkReady = false;
            LanNode old = node;
            node = null;
            // 文档 I/O 可能仍在等待，监听端口不能跟着排队，否则新服务会撞上旧服务的 2425。
            if (old != null) old.stopListening();
            LanNode starting = startingNode;
            startingNode = null;
            if (starting != null) starting.stopListening();
            // 先使全部旧任务失效，再在队列末尾关闭节点/数据库；不能先读取 null 再让排队任务打开端口。
            io.execute(() -> {
                try {
                    if (old != null) old.close();
                }
                finally {
                    try {
                        store.recoverPending();
                    }
                    finally {
                        store.close();
                        historyMirror.close();
                    }
                }
            });
            io.shutdown();
        }
        waiting.clear();
        cancelTransfer();
        connections.releaseNetwork();
        main.removeCallbacks(notifyChanges);
        main.removeCallbacks(notifyTransfers);
        observers.clear();
        retries.shutdownNow();
        textRetries.shutdownNow();
        transferWorker.shutdownNow();
        receiveWorker.shutdownNow();
        discovery.shutdownNow();
        archive.shutdownNow();
        toolTasks.shutdownNow();
        guestTasks.shutdownNow();
        guestCleanup.shutdown();
        // shutdownNow 会丢弃尚未执行的复制任务，它们不会进入 finally；销毁时也需归还 IME 授权。
        Runnable cleanup = transferCleanup;
        if (cleanup != null) cleanup.run();
        super.onDestroy();
    }
}
