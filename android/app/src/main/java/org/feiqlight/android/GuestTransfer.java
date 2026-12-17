package org.feiqlight.android;

import android.content.Context;
import android.os.CancellationSignal;
import org.feiqlight.android.core.*;
import org.json.*;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;

/** 临时访客只访问本次文件；共享、远控的证书授权不参与此端口。 */
final class GuestTransfer implements AutoCloseable {
    private static final class Download {
        final LanNode.Source source;final String id,relative;
        final String name;final long size,modified;
        Download(LanNode.Source source,String relative){this.source=source;this.relative=relative;id=SharedFiles.random(16);name=source.name();size=source.size();modified=source.modified();}
    }
    private static final class DownloadDirectory {
        final String id=SharedFiles.random(16),path,name;
        final List<Download> files=new ArrayList<>();
        DownloadDirectory(String path,String name){this.path=path;this.name=name;}
    }
    private static final class Upload {
        final String id,name,relative;final long size;final File partial,target;long offset,time;boolean canceled,moved,placed,saved;String warning="";
        boolean saving, registered;CountDownLatch finished;volatile LanNode.Transfer saveTask;
        RandomAccessFile output;long flushed,touched;
        Upload(String name,long size,File directory,String relative){this.name=name;this.size=size;this.relative=relative;id=SharedFiles.random(32);target=new File(directory,id);partial=new File(directory,".fq-guest-"+id+".part");}
    }
    private static String uploadStatus(Upload upload) throws org.json.JSONException {
        return new JSONObject().put("id", upload.id).put("offset", upload.offset).put("complete", upload.saved)
                .put("saving", upload.saving).put("warning", upload.warning).toString();
    }
    static final class TextEntry {
        final int sequence;
        final String text;
        /** 仅供本机底部面板按双方实际先后排成对话并显示时间；不进入 /api/text 响应，也不落盘。 */
        final long order,time;
        TextEntry(int sequence,String text,long order){this.sequence=sequence;this.text=text;this.order=order;this.time=System.currentTimeMillis();}
    }
    static final int TEXT_BYTE_LIMIT=4096,TEXT_COUNT_LIMIT=64,TEXT_SESSION_BYTE_LIMIT=128*1024,TEXT_INTERVAL_MILLISECONDS=250;
    static final long UPLOAD_QUOTA=100L*1024*1024*1024;
    static final int UPLOAD_FILE_LIMIT=1000, UPLOAD_TASK_LIMIT=4096;
    static final int DEFAULT_LIFETIME_MINUTES = 60;
    static final int MAX_LIFETIME_DAYS = 36500;
    static final int MAX_LIFETIME_HOURS = MAX_LIFETIME_DAYS * 24;
    static final int MAX_LIFETIME_MINUTES = MAX_LIFETIME_DAYS * 1440;
    static final String UNIT_MINUTES = "minutes", UNIT_HOURS = "hours", UNIT_DAYS = "days", UNIT_NEVER = "never";
    static final String LIFETIME_KEY = "guest_lifetime_minutes", LIFETIME_UNIT_KEY = "guest_lifetime_unit";
    static final String ALLOW_UPLOAD_KEY = "guest_allow_upload", ALLOW_TEXT_KEY = "guest_allow_text";

    static String normalizeUnit(String unit) {
        if (UNIT_MINUTES.equals(unit) || UNIT_HOURS.equals(unit)
                || UNIT_DAYS.equals(unit) || UNIT_NEVER.equals(unit)) {
            return unit;
        }
        return "";
    }

    static String unitLabel(String unit) {
        String normalized = normalizeUnit(unit);
        if (UNIT_HOURS.equals(normalized)) return "小时";
        if (UNIT_DAYS.equals(normalized)) return "天数";
        if (UNIT_NEVER.equals(normalized)) return "不过期";
        return "分钟";
    }

    static int parseLifetimeMinutes(String value, String unit) {
        String normalized = normalizeUnit(unit);
        if (normalized.isEmpty()) throw new IllegalArgumentException("请选择有效的链接有效期单位");
        if (UNIT_NEVER.equals(normalized)) return 0;
        int max = UNIT_DAYS.equals(normalized) ? MAX_LIFETIME_DAYS
                : UNIT_HOURS.equals(normalized) ? MAX_LIFETIME_HOURS : MAX_LIFETIME_MINUTES;
        int factor = UNIT_DAYS.equals(normalized) ? 1440 : UNIT_HOURS.equals(normalized) ? 60 : 1;
        String label = UNIT_DAYS.equals(normalized) ? "天数" : UNIT_HOURS.equals(normalized) ? "小时数" : "分钟数";
        String trimmed = value == null ? "" : value.trim();
        long parsed;
        try {
            if (!trimmed.matches("[0-9]+")) throw new NumberFormatException();
            parsed = Long.parseLong(trimmed);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("请输入 1–" + max + " 的整数" + label);
        }
        if (parsed < 1 || parsed > max) {
            throw new IllegalArgumentException("请输入 1–" + max + " 的整数" + label);
        }
        return (int) (parsed * factor);
    }

    private static String rawUnit(android.content.SharedPreferences prefs) {
        try { return normalizeUnit(prefs.getString(LIFETIME_UNIT_KEY, "")); }
        catch (ClassCastException e) { return ""; }
    }

    static int lifetimeMinutes(Context context) {
        android.content.SharedPreferences prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        if (UNIT_NEVER.equals(rawUnit(prefs))) return 0;
        int minutes;
        try { minutes = prefs.getInt(LIFETIME_KEY, DEFAULT_LIFETIME_MINUTES); }
        catch (ClassCastException e) { return DEFAULT_LIFETIME_MINUTES; }
        return minutes >= 1 && minutes <= MAX_LIFETIME_MINUTES ? minutes : DEFAULT_LIFETIME_MINUTES;
    }

    static String lifetimeUnit(Context context) {
        android.content.SharedPreferences prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE);
        String unit = rawUnit(prefs);
        if (UNIT_NEVER.equals(unit)) return UNIT_NEVER;
        int minutes = lifetimeMinutes(context);
        if (UNIT_DAYS.equals(unit) && minutes % 1440 == 0) return UNIT_DAYS;
        if (UNIT_HOURS.equals(unit) && minutes % 60 == 0) return UNIT_HOURS;
        return UNIT_MINUTES;
    }

    static String lifetimeDisplayValue(Context context) {
        String unit = lifetimeUnit(context);
        if (UNIT_NEVER.equals(unit)) return "";
        int minutes = lifetimeMinutes(context);
        int value = UNIT_DAYS.equals(unit) ? minutes / 1440 : UNIT_HOURS.equals(unit) ? minutes / 60 : minutes;
        return Integer.toString(value);
    }

    static boolean allowUpload(Context context) {
        try { return context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(ALLOW_UPLOAD_KEY, false); }
        catch (ClassCastException e) { return false; }
    }

    static boolean allowText(Context context) {
        try { return context.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean(ALLOW_TEXT_KEY, false); }
        catch (ClassCastException e) { return false; }
    }

    private static void commitSettings(
            android.content.SharedPreferences prefs,
            String[] keys,
            java.util.function.Consumer<android.content.SharedPreferences.Editor> write,
            String failureMessage) throws IOException {
        Map<String, ?> previous = prefs.getAll();
        android.content.SharedPreferences.Editor editor = prefs.edit();
        write.accept(editor);
        if (editor.commit()) return;
        android.content.SharedPreferences.Editor rollback = prefs.edit();
        for (String key : keys) {
            Object old = previous.get(key);
            if (old == null) rollback.remove(key);
            else if (old instanceof Boolean) rollback.putBoolean(key, (Boolean) old);
            else if (old instanceof Integer) rollback.putInt(key, (Integer) old);
            else rollback.putString(key, old.toString());
        }
        rollback.commit();
        throw new IOException(failureMessage);
    }

    static void saveLifetime(Context context, String value) throws IOException {
        saveLifetime(context, value, UNIT_MINUTES);
    }

    static void saveLifetime(Context context, String value, String unit) throws IOException {
        int minutes = parseLifetimeMinutes(value, unit);
        String normalized = normalizeUnit(unit);
        commitSettings(
                context.getSharedPreferences("settings", Context.MODE_PRIVATE),
                new String[]{LIFETIME_KEY, LIFETIME_UNIT_KEY},
                e -> e.putInt(LIFETIME_KEY, minutes).putString(LIFETIME_UNIT_KEY, normalized),
                "有效期保存失败，请重试");
    }

    static void saveOptions(Context context, boolean allowUpload, boolean allowText) throws IOException {
        commitSettings(
                context.getSharedPreferences("settings", Context.MODE_PRIVATE),
                new String[]{ALLOW_UPLOAD_KEY, ALLOW_TEXT_KEY},
                e -> e.putBoolean(ALLOW_UPLOAD_KEY, allowUpload).putBoolean(ALLOW_TEXT_KEY, allowText),
                "临时传输配置保存失败，请重试");
    }

    static void saveConfig(Context context, String value, String unit, boolean allowUpload, boolean allowText)
            throws IOException {
        int minutes = parseLifetimeMinutes(value, unit);
        String normalized = normalizeUnit(unit);
        commitSettings(
                context.getSharedPreferences("settings", Context.MODE_PRIVATE),
                new String[]{LIFETIME_KEY, LIFETIME_UNIT_KEY, ALLOW_UPLOAD_KEY, ALLOW_TEXT_KEY},
                e -> e.putInt(LIFETIME_KEY, minutes)
                        .putString(LIFETIME_UNIT_KEY, normalized)
                        .putBoolean(ALLOW_UPLOAD_KEY, allowUpload)
                        .putBoolean(ALLOW_TEXT_KEY, allowText),
                "临时传输配置保存失败，请重试");
    }

    static String formatRemaining(long minutes) {
        long clamped = Math.max(0L, minutes);
        if (clamped <= 120) return "剩余约 " + clamped + " 分钟";
        if (clamped < 1440) {
            long hours = clamped / 60, rem = clamped % 60;
            return "剩余约 " + hours + " 小时" + (rem > 0 ? " " + rem + " 分钟" : "");
        }
        long days = clamped / 1440, remHours = (clamped % 1440) / 60;
        return "剩余约 " + days + " 天" + (remHours > 0 ? " " + remHours + " 小时" : "");
    }
    private final Context context;
    private final Map<String,Download> downloads=new LinkedHashMap<>();
    private final Map<String,DownloadDirectory> directories=new LinkedHashMap<>();
    private final Map<String,Upload> uploads=new LinkedHashMap<>();
    private final Map<String,Upload> requests=new HashMap<>();
    private final File directory;
    final boolean allowUpload;
    final boolean allowText;
    private final List<TextEntry> publishedTexts=new ArrayList<>(),receivedTexts=new ArrayList<>();
    private int publishedTextBytes,receivedTextBytes;
    private long nextPublishedText,nextReceivedText,textOrder;
    private boolean textsEnded;
    volatile Runnable textEnded=()->{};
    private final ToolsHttp http;
    private final ScheduledExecutorService expiry=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"guest-expiry");t.setDaemon(true);return t;});
    private volatile boolean closed;
    private boolean cleaned;
    private Runnable closedCallback;
    enum StopReason { MANUAL, NETWORK, EXPIRED }
    private volatile boolean stopping;
    private volatile StopReason endReason = StopReason.MANUAL;
    private volatile boolean awaitingRestore;
    private long reserved;
    private int activeUploads;
    private int openUploads;
    private boolean archiveBusy;
    private InputStream archiveInput;
    private volatile CancellationSignal archiveCancellation;
    final String token;
    final boolean loopback;
    final boolean neverExpires;
    final long until;
    private final long deadline;
    volatile String cleanupError="";
    Runnable received=()->{};
    interface UploadSaver {void save(File file,String name,String relative,LanNode.Transfer task)throws IOException;}
    UploadSaver saveUpload;
    java.util.function.Consumer<String> warning=text->{};
    GuestTransfer(Context context,List<LanNode.Source> sources,boolean allowUpload,boolean loopback)throws IOException {
        this(context,sources,allowUpload,loopback,loopback?null:new LanNetwork(context.getSystemService(android.net.ConnectivityManager.class)));
    }
    GuestTransfer(Context context,List<LanNode.Source> sources,boolean allowUpload,boolean loopback,boolean allowText)throws IOException {
        this(context,sources,Collections.emptyMap(),allowUpload,loopback,loopback?null:new LanNetwork(context.getSystemService(android.net.ConnectivityManager.class)),allowText);
    }
    GuestTransfer(Context context,List<LanNode.Source> sources,boolean allowUpload,boolean loopback,LanNode.SocketBinding binding)throws IOException {
        this(context,sources,Collections.emptyMap(),allowUpload,loopback,binding);
    }
    GuestTransfer(Context context,List<LanNode.Source> sources,Map<String,String> relatives,boolean allowUpload,boolean loopback,LanNode.SocketBinding binding)throws IOException {
        this(context,sources,relatives,allowUpload,loopback,binding,false);
    }
    GuestTransfer(Context context,List<LanNode.Source> sources,Map<String,String> relatives,boolean allowUpload,boolean loopback,LanNode.SocketBinding binding,boolean allowText)throws IOException {
        this(context, sources, relatives, allowUpload, loopback, binding, allowText, null);
    }

    GuestTransfer(Context context, List<LanNode.Source> sources, Map<String, String> relatives,
                  boolean allowUpload, boolean loopback, LanNode.SocketBinding binding, boolean allowText,
                  GuestLink restored) throws IOException {
        if(!loopback&&binding==null)throw new IOException("请先连接局域网");
        this.loopback = loopback;
        awaitingRestore = restored != null;
        token = restored == null ? SharedFiles.random(32) : restored.token;
        this.context=context.getApplicationContext();this.allowUpload=allowUpload;this.allowText=allowText;directory=new File(context.getFilesDir(),"received");
        saveUpload=(file,name,relative,task)->new ReceivedStorage(this.context).save(file,name,relative,task);
        if(allowUpload)Files.createDirectories(directory.toPath());
        if(sources.size()>StoreZipWriter.MAX_ENTRIES)throw new IOException("单次最多 5000 个文件");
        Map<String,DownloadDirectory> directoryPaths=new HashMap<>();
        for(LanNode.Source source:sources){
            String relative=relatives.get(source.key());if(!Protocol.safeName(source.name())||source.size()<0||relative!=null&&(!Protocol.safeRelativePath(relative)||!relative.endsWith("/"+source.name())))throw new IOException("文件名、目录或大小无效");
            Download file=new Download(source,relative);downloads.put(file.id,file);
            if(relative!=null){
                String[] parts=relative.split("/");String path="";
                for(int index=0;index<parts.length-1;index++){
                    path=path.isEmpty()?parts[index]:path+"/"+parts[index];
                    if(index!=0&&index!=parts.length-2)continue;
                    DownloadDirectory directory=directoryPaths.get(path);
                    if(directory==null){directory=new DownloadDirectory(path,parts[index]);directoryPaths.put(path,directory);directories.put(directory.id,directory);}
                }
            }
        }
        // 入口只登记分享根和有直接文件的目录，再用冻结清单填满各入口的授权子树。
        for(Download file:downloads.values())if(file.relative!=null){
            String[] parts=file.relative.split("/");String path="";
            for(int index=0;index<parts.length-1;index++){
                path=path.isEmpty()?parts[index]:path+"/"+parts[index];
                DownloadDirectory directory=directoryPaths.get(path);if(directory!=null)directory.files.add(file);
            }
        }
        if(downloads.isEmpty()&&!allowUpload&&!allowText)throw new IOException("请先选择文件、开启接收或允许文本互传");
        int minutes = lifetimeMinutes(context);
        long now = System.currentTimeMillis();
        until = restored != null ? restored.until : minutes == 0 ? 0L : now + minutes * 60_000L;
        neverExpires = until == 0;
        long remaining = until - now;
        if (!neverExpires && remaining <= 0) throw new IOException("分享已到期");
        deadline = neverExpires ? Long.MAX_VALUE : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(remaining);
        http = new ToolsHttp(restored == null ? 0 : restored.port, loopback, this::handle, null,
                loopback ? null : binding, 1048576, true);
        expiry.scheduleWithFixedDelay(() -> {
            List<Upload> current;
            synchronized (this) { current = new ArrayList<>(uploads.values()); }
            for (Upload upload : current) {
                synchronized (upload) {
                    if (upload.output != null && System.nanoTime() - upload.touched > TimeUnit.SECONDS.toNanos(5)) {
                        try { closeUpload(upload, true); }
                        catch (IOException error) { warning.accept("上传缓冲写入失败：" + error.getMessage()); }
                    }
                }
            }
        }, 1, 1, TimeUnit.SECONDS);
        if (!neverExpires) {
            expiry.schedule(() -> {
                requestStop(StopReason.EXPIRED);
                close();
            }, remaining, TimeUnit.MILLISECONDS);
        }
    }

    String title() {
        if (downloads.isEmpty()) return allowUpload ? (allowText ? "接收文件与文本互传" : "接收文件") : "文本互传";
        String name = downloads.values().iterator().next().name;
        return downloads.size() == 1 ? name : name + " 等 " + downloads.size() + " 个文件";
    }
    int port() { return http.port(); }
    void activateRestored() { awaitingRestore = false; }
    boolean active() {
        boolean active = !closed && !stopping && (neverExpires || deadline - System.nanoTime() > 0);
        if (!active) clearTexts();
        return active;
    }
    long remainingMinutes() {
        if (neverExpires) return -1L;
        return Math.max(0, (long) Math.ceil((deadline - System.nanoTime()) / 60000000000.0));
    }
    String url(String address){return "http://"+address+":"+port()+"/#"+token;}
    private void check()throws ToolsHttp.Failure{if(!active())throw new ToolsHttp.Failure(410,"临时传输已结束，请让对方重新开启","sessionEnded");}
    private void authorize(ToolsHttp.Request request)throws IOException {
        check();String supplied=request.header("X-FQ-Guest");if(!request.path.equals("/api/text")&&supplied.isEmpty()&&(request.method.equals("GET")||request.method.equals("HEAD")))supplied=request.parameter("token");
        if(!token.equals(supplied))throw new ToolsHttp.Failure(403,"链接无效，请使用对方分享的完整链接");
    }
    private void handle(ToolsHttp.Request request,ToolsHttp.Response response)throws Exception {
        if (awaitingRestore) throw new ToolsHttp.Failure(503, "分享正在恢复，请稍后刷新");
        check();
        if(request.method.equals("GET")&&(request.path.equals("/")||request.path.equals("/guest.css")||request.path.equals("/guest.js")||request.path.equals("/qrcodegen.js"))) {
            String name=request.path.equals("/")?"guest.html":request.path.substring(1);
            try(InputStream input=context.getAssets().open(name);ByteArrayOutputStream data=new ByteArrayOutputStream()){byte[] buffer=new byte[8192];int count;while((count=input.read(buffer))!=-1)data.write(buffer,0,count);response.bytes(200,name.endsWith(".js")?"application/javascript; charset=utf-8":name.endsWith(".css")?"text/css; charset=utf-8":"text/html; charset=utf-8",data.toByteArray(),"");}return;
        }
        if(request.path.equals("/favicon.ico")){response.bytes(204,"image/x-icon",new byte[0],"");return;}
        authorize(request);
        if(request.method.equals("GET")&&request.path.equals("/api/guest")) {
            JSONArray list=new JSONArray();for(Download file:downloads.values())list.put(new JSONObject().put("id",file.id).put("name",file.name).put("relativePath",file.relative).put("size",file.size));
            JSONArray folders=new JSONArray();
            for(DownloadDirectory directory:directories.values()){
                long size=0;for(Download file:directory.files)size+=file.size;
                folders.put(new JSONObject().put("id",directory.id).put("name",directory.name).put("relativePath",directory.path).put("count",directory.files.size()).put("size",size));
            }
            JSONObject archive=new JSONObject().put("enabled",true).put("maxEntries",StoreZipWriter.MAX_ENTRIES).put("maxBytes",StoreZipWriter.MAX_BYTES);
            JSONObject textLimits=new JSONObject().put("maxBytes",TEXT_BYTE_LIMIT).put("maxEntries",TEXT_COUNT_LIMIT).put("maxTotalBytes",TEXT_SESSION_BYTE_LIMIT).put("intervalMilliseconds",TEXT_INTERVAL_MILLISECONDS);
            response.json(new JSONObject()
                    .put("files", list)
                    .put("directories", folders)
                    .put("archive", archive)
                    .put("upload", allowUpload)
                    .put("text", allowText)
                    .put("textLimits", textLimits)
                    .put("requestIds", true)
                    .put("folders", true)
                    .put("neverExpires", neverExpires)
                    .put("until", neverExpires ? JSONObject.NULL : java.time.Instant.ofEpochMilli(until).toString())
                    .put("remainingMilliseconds", neverExpires
                            ? JSONObject.NULL
                            : Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())))
                    .put("limit", UPLOAD_QUOTA)
                    .put("countLimit", UPLOAD_FILE_LIMIT)
                    .toString(), "");
            return;
        }
        if((request.method.equals("GET")||request.method.equals("HEAD"))&&request.path.equals("/file")){send(request,response);return;}
        if(request.method.equals("GET")&&request.path.equals("/archive")){archive(request,response);return;}
        if(request.path.equals("/api/text")){handleText(request,response);return;}
        if(!allowUpload)throw new ToolsHttp.Failure(403,"对方未开启浏览器接收");
        if(request.method.equals("POST")&&request.path.equals("/api/prepare")) {
            if(!request.header("Content-Type").startsWith("application/json"))throw new ToolsHttp.Failure(400,"请求格式错误");
            JSONObject data=new JSONObject(new String(request.body,java.nio.charset.StandardCharsets.UTF_8));String name=data.optString("name");long size=data.optLong("size",-1);Upload upload;
            if(!Protocol.safeName(name)||size<0||size>UPLOAD_QUOTA)throw new ToolsHttp.Failure(400,"文件名或大小无效");
            Object requestId=data.isNull("requestId")?null:data.opt("requestId"),relativePath=data.isNull("relativePath")?null:data.opt("relativePath");
            if(requestId!=null&&!(requestId instanceof String)||relativePath!=null&&!(relativePath instanceof String))throw new ToolsHttp.Failure(400,"上传标识或目录结构无效");
            String key=(String)requestId,relative=(String)relativePath;
            if(key!=null&&!key.matches("[a-f0-9]{32}")||relative!=null&&(!Protocol.safeRelativePath(relative)||!relative.substring(relative.lastIndexOf('/')+1).equals(name)))throw new ToolsHttp.Failure(400,"上传标识或目录结构无效");
            synchronized (this) {
                check();
                upload = key == null ? null : requests.get(key);
                if (upload == null) {
                    if (uploads.size() >= UPLOAD_TASK_LIMIT) throw new ToolsHttp.Failure(409, "本次上传任务过多，请重新开启临时传输");
                    if (activeUploads >= UPLOAD_FILE_LIMIT || size > UPLOAD_QUOTA - reserved)
                        throw new ToolsHttp.Failure(409, "本次接收已达 1000 个文件或 100 GiB 上限，请重新开启");
                    LanNode.requireSpace(directory, size);
                    upload = new Upload(name, size, directory, relative);
                    Files.createFile(upload.partial.toPath());
                    uploads.put(upload.id, upload);
                    if (key != null) requests.put(key, upload);
                    reserved += size;
                    activeUploads++;
                }
            }
            String status;
            synchronized (upload) {
                check();
                if (upload.canceled) throw new ToolsHttp.Failure(410, "上传已取消", "taskCanceled");
                if (!upload.name.equals(name) || upload.size != size || !Objects.equals(upload.relative, relative))
                    throw new ToolsHttp.Failure(409, "上传标识已用于其他文件");
                status = uploadStatus(upload);
            }
            response.json(status, "");
            return;
        }
        String cancelKey=request.parameter("requestId");boolean cancelRequest=request.method.equals("POST")&&request.path.equals("/api/cancel")&&!cancelKey.isEmpty();
        if(cancelRequest&&!cancelKey.matches("[a-f0-9]{32}"))throw new ToolsHttp.Failure(400,"上传标识无效");
        Upload upload;synchronized(this){upload=cancelRequest?requests.get(cancelKey):uploads.get(request.parameter("id"));
            if(upload==null){if(!cancelRequest)throw new ToolsHttp.Failure(404,"上传任务不存在");if(uploads.size()>=UPLOAD_TASK_LIMIT)throw new ToolsHttp.Failure(409,"本次上传任务过多，请重新开启临时传输");
                // 取消先到时保留有界记录，迟到的准备请求不能重新占用配额。
                upload=new Upload("",0,directory,null);upload.canceled=true;uploads.put(upload.id,upload);requests.put(cancelKey,upload);}}
        if(request.method.equals("POST")&&request.path.equals("/api/finish")){finishUpload(upload,response);return;}
        synchronized(upload) {
            check();if(upload.canceled){if(cancelRequest){response.json("{\"ok\":true}","");return;}throw new ToolsHttp.Failure(410,"上传已取消","taskCanceled");}
            if (request.method.equals("GET") && request.path.equals("/api/upload-status")) {
                response.json(uploadStatus(upload), "");
                return;
            }
            if(request.method.equals("POST")&&request.path.equals("/api/cancel")){
                if(upload.saved||upload.moved||upload.saving)throw new ToolsHttp.Failure(409,"文件已完整上传，正在保存");
                closeUpload(upload,false);
                Files.deleteIfExists(upload.partial.toPath());
                synchronized(this){upload.canceled=true;reserved=Math.max(0,reserved-upload.size);activeUploads--;}
                response.json("{\"ok\":true}","");return;
            }
            if(upload.saved){response.json(new JSONObject().put("offset",upload.offset).put("complete",true).toString(),"");return;}
            if(request.method.equals("POST")&&request.path.equals("/api/chunk")) {
                if(upload.moved||upload.saving)throw new ToolsHttp.Failure(409,"文件已完整上传，请重试完成保存");
                long offset;try{offset=Long.parseLong(request.parameter("offset"));}catch(NumberFormatException e){throw new ToolsHttp.Failure(400,"上传位置无效");}
                if(offset!=upload.offset||request.body.length==0||request.body.length>upload.size-upload.offset)throw new ToolsHttp.Failure(409,"上传位置已变化，请重试");
                LanNode.requireSpace(directory,request.body.length);
                if(upload.output==null){synchronized(this){if(openUploads>=4)throw new ToolsHttp.Failure(429,"同时上传的文件过多，请稍后重试");openUploads++;}
                    try{upload.output=new RandomAccessFile(upload.partial,"rw");}catch(IOException error){synchronized(this){openUploads--;}throw error;}}
                upload.output.seek(upload.offset);upload.output.write(request.body);upload.offset=upload.output.length();upload.touched=System.nanoTime();
                if(upload.offset-upload.flushed>=8L*1024*1024){upload.output.getFD().sync();upload.flushed=upload.offset;}
                response.json(new JSONObject().put("offset",upload.offset).toString(),"");return;
            }
            throw new ToolsHttp.Failure(404,"没有此操作");
        }
    }
    private void closeUpload(Upload upload,boolean flush)throws IOException {
        if(upload.output==null)return;RandomAccessFile output=upload.output;upload.output=null;
        try{if(flush)output.getFD().sync();}finally{try{output.close();}finally{synchronized(this){openUploads--;}}}
    }
    private void finishUpload(Upload upload,ToolsHttp.Response response)throws Exception {
        CountDownLatch previous;
        synchronized(upload){
            check();if(upload.canceled)throw new ToolsHttp.Failure(410,"上传已取消","taskCanceled");
            if(upload.saved){response.json(new JSONObject().put("complete",true).put("name",upload.name).put("warning",upload.warning).toString(),"");return;}
            if(upload.offset!=upload.size)throw new ToolsHttp.Failure(409,"文件尚未完整上传");
            previous=upload.saving?upload.finished:null;
            if(previous==null){closeUpload(upload,true);upload.saving=true;upload.finished=new CountDownLatch(1);upload.saveTask=new LanNode.Transfer();}
        }
        if(previous!=null){
            while(!previous.await(250,TimeUnit.MILLISECONDS))check();
            finishUpload(upload,response);return;
        }
        try {
                check();
                if (!upload.moved) {
                    Files.move(upload.partial.toPath(), upload.target.toPath());
                    upload.moved = true;
                    upload.time = System.currentTimeMillis();
                }
                // 私有接收区已拥有完整文件。先登记，再进入可被停止的系统目录导出。
                if (!upload.registered) {
                    String meta = new JSONObject().put("size", upload.size).put("time", upload.time)
                            .put("relativePath", upload.relative).toString();
                    android.content.SharedPreferences guests = context.getSharedPreferences("guest_received", Context.MODE_PRIVATE);
                    if (!guests.edit().putString(upload.id, upload.name).putString("meta:" + upload.id, meta).commit()) {
                        guests.edit().remove(upload.id).remove("meta:" + upload.id).commit();
                        throw new IOException("文件已接收，接收记录未能写入");
                    }
                    upload.registered = true;
                }
                ReceivedStorage storage=new ReceivedStorage(context);
                if(!upload.placed) {
                    try{saveUpload.save(upload.target,upload.name,upload.relative,upload.saveTask);}
                    catch (IOException e) {
                        if (upload.saveTask.isCancelled()) {
                            check();
                            throw e;
                        }
                        upload.warning = e.getMessage();
                    }
                    upload.placed=true;
                }
                check();
                if(!storage.exists(upload.target))throw new IOException("已接收的本机文件已删除，请重新选择文件上传");
                synchronized(upload){upload.saved=true;}
                if(!upload.warning.isEmpty())warning.accept(upload.warning);
                received.run();
                response.json(new JSONObject().put("complete",true).put("name",upload.name).put("warning",upload.warning).toString(),"");return;
        } finally {
            synchronized (upload) {
                upload.saveTask.close();
                upload.saveTask = null;
                upload.saving = false;
                upload.finished.countDown();
                if (stopping) cleanUnregistered(upload);
            }
        }
    }
    private void cleanUnregistered(Upload upload) throws IOException {
        if (!upload.registered) Files.deleteIfExists((upload.moved ? upload.target : upload.partial).toPath());
    }
    List<TextEntry> texts(boolean published) {
        if(!active())return Collections.emptyList();
        synchronized(this){return textsEnded?Collections.emptyList():new ArrayList<>(published?publishedTexts:receivedTexts);}
    }
    synchronized void publishText(String text)throws IOException {
        checkText();addText(true,text);
    }
    private void checkText()throws ToolsHttp.Failure {
        check();
        if(textsEnded)throw new ToolsHttp.Failure(410,"临时传输已结束，请让对方重新开启","sessionEnded");
        if(!allowText)throw new ToolsHttp.Failure(403,"对方未开启文本互传");
    }
    private void addText(boolean published,String text)throws IOException {
        if(text==null||text.isEmpty()||text.chars().allMatch(c->c==0))throw new ToolsHttp.Failure(400,"请输入非空的纯文本");
        int bytes;
        try{bytes=java.nio.charset.StandardCharsets.UTF_8.newEncoder().encode(java.nio.CharBuffer.wrap(text)).remaining();}
        catch(java.nio.charset.CharacterCodingException error){throw new ToolsHttp.Failure(400,"文本包含无效的 Unicode 字符");}
        if(bytes>TEXT_BYTE_LIMIT)throw new ToolsHttp.Failure(413,"单条文本最多 4096 UTF-8 字节");
        List<TextEntry> entries=published?publishedTexts:receivedTexts;
        int total=published?publishedTextBytes:receivedTextBytes;
        if(entries.size()>=TEXT_COUNT_LIMIT||bytes>TEXT_SESSION_BYTE_LIMIT-total)throw new ToolsHttp.Failure(409,"本方向已达 64 条或 128 KiB 文本上限，请重新开启会话");
        long now=System.nanoTime(),next=published?nextPublishedText:nextReceivedText;
        if(now<next)throw new ToolsHttp.Failure(429,"发送过于频繁，请稍等片刻再发送（每 250 毫秒最多一条）");
        entries.add(new TextEntry(entries.size()+1,text,++textOrder));
        if(published){publishedTextBytes+=bytes;nextPublishedText=now+TimeUnit.MILLISECONDS.toNanos(TEXT_INTERVAL_MILLISECONDS);}
        else{receivedTextBytes+=bytes;nextReceivedText=now+TimeUnit.MILLISECONDS.toNanos(TEXT_INTERVAL_MILLISECONDS);}
    }
    private void handleText(ToolsHttp.Request request,ToolsHttp.Response response)throws IOException {
        checkText();
        if(request.method.equals("GET")) {
            String value=request.parameter("after");int after=0;
            if(!value.isEmpty())try{if(!value.matches("[0-9]+"))throw new NumberFormatException();after=Integer.parseInt(value);if(after>TEXT_COUNT_LIMIT)throw new NumberFormatException();}
            catch(NumberFormatException error){throw new ToolsHttp.Failure(400,"文本读取位置无效");}
            try {
                JSONArray items=new JSONArray();int last;
                synchronized(this){checkText();for(TextEntry entry:publishedTexts)if(entry.sequence>after)items.put(new JSONObject().put("seq",entry.sequence).put("text",entry.text));last=publishedTexts.size();}
                checkText();response.json(new JSONObject().put("items",items).put("last",last).toString(),"");return;
            }catch(JSONException error){throw new IOException("文本响应无法生成",error);}
        }
        if(request.method.equals("POST")) {
            if(!request.header("Content-Type").toLowerCase(Locale.ROOT).startsWith("application/json"))throw new ToolsHttp.Failure(400,"请使用 JSON 请求体发送纯文本");
            if(request.body.length>32768)throw new ToolsHttp.Failure(413,"单条文本最多 4096 UTF-8 字节");
            String text;
            try {
                String json=java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(request.body)).toString();
                Object value=new JSONObject(json).opt("text");if(!(value instanceof String))throw new ToolsHttp.Failure(400,"请输入非空的纯文本");text=(String)value;
            }catch(JSONException|java.nio.charset.CharacterCodingException error){throw new ToolsHttp.Failure(400,"文本请求内容无效");}
            synchronized(this){checkText();addText(false,text);}
            response.json("{\"ok\":true}","");return;
        }
        throw new ToolsHttp.Failure(405,"文本互传仅支持读取或发送");
    }
    private void clearTexts() {
        Runnable ended;
        synchronized(this){
            if(textsEnded)return;
            textsEnded=true;publishedTexts.clear();receivedTexts.clear();publishedTextBytes=receivedTextBytes=0;nextPublishedText=nextReceivedText=0;
            ended=textEnded;textEnded=()->{};
        }
        ended.run();
    }
    private void checkSnapshot(Download file) throws IOException {
        if(!file.name.equals(file.source.name())||file.size!=file.source.size()||file.modified!=file.source.modified())
            throw new ToolsHttp.Failure(409,"原文件已变化，请让对方重新选择");
    }
    private void validateArchiveSource(Download file,InputStream input)throws IOException {
        check();
        checkSnapshot(file);
        if(file.source instanceof DocumentSource)((DocumentSource)file.source).check(archiveCancellation);
        else try(InputStream probe=file.source.open(0)) {
            if(probe instanceof FileInputStream&&((FileInputStream)probe).getChannel().size()!=file.size)
                throw new IOException("原文件长度已变化");
        }
        if(input instanceof FileInputStream&&((FileInputStream)input).getChannel().size()!=file.size)
            throw new IOException("原文件长度已变化");
    }
    private InputStream openArchiveSource(Download file)throws IOException {
        check();
        CancellationSignal cancellation=archiveCancellation;
        if(cancellation!=null)cancellation.throwIfCanceled();
        InputStream input=file.source instanceof DocumentSource?((DocumentSource)file.source).open(0,cancellation):file.source.open(0);
        try {
            synchronized(this){check();archiveInput=input;}
            validateArchiveSource(file,input);
            return input;
        }catch(IOException|RuntimeException error){input.close();throw error;}
    }
    private void archive(ToolsHttp.Request request,ToolsHttp.Response response)throws IOException {
        String scope=request.parameter("scope"),id=request.parameter("dir");
        DownloadDirectory directory=null;
        if(scope.equals("all")&&id.isEmpty()) { }
        else if(scope.isEmpty()&&!id.isEmpty()) {
            directory=directories.get(id);
            if(directory==null)throw new ToolsHttp.Failure(404,"目录不在本次分享中");
        }else throw new ToolsHttp.Failure(400,"请选择下载全部或本次分享的目录");
        if(!request.header("Range").isEmpty())throw new ToolsHttp.Failure(416,"打包下载暂不支持续传，请重新下载");
        List<Download> files=new ArrayList<>(directory==null?downloads.values():directory.files);
        int prefix=directory==null?0:directory.path.lastIndexOf('/')+1;
        CancellationSignal cancellation=new CancellationSignal();
        synchronized(this){
            check();
            if(archiveBusy)throw new ToolsHttp.Failure(409,"已有一个打包下载正在进行，请等它完成后重试");
            archiveBusy=true;archiveCancellation=cancellation;
        }
        ScheduledFuture<?> disconnectCheck=null;
        try {
            // query/open 尚未返回时也能取消，不能等输入流登记之后才响应停止或浏览器断开。
            disconnectCheck=expiry.scheduleWithFixedDelay(()->{
                try{check();response.checkConnection();}
                catch(IOException error){cancellation.cancel();}
            },0,100,TimeUnit.MILLISECONDS);
            List<StoreZipWriter.Entry> entries=new ArrayList<>();
            for(Download file:files)entries.add(new StoreZipWriter.Entry(
                directory==null?(file.relative==null?file.name:file.relative):file.relative.substring(prefix),file.size,file.modified,
                ()->openArchiveSource(file),input->validateArchiveSource(file,input)));
            StoreZipWriter writer;
            try { writer=new StoreZipWriter(entries); }
            catch(IOException error){throw new ToolsHttp.Failure(409,error.getMessage());}
            try { writer.prepare(()->{check();response.processing();}); }
            catch(ToolsHttp.Failure error){throw error;}
            catch(IOException error){throw new ToolsHttp.Failure(409,"原文件已变化或不可用，请让对方重新选择");}
            check();
            String name=directory==null?"飞Q-全部文件.zip":directory.name+".zip";
            String encoded=ToolsHttp.encodeDownloadName(name);
            response.begin(200,"application/zip",writer.contentLength(),"Content-Disposition: attachment; filename*=UTF-8''"+encoded+"\r\n");
            StoreZipWriter.Check archiveCheck=()->{check();response.checkConnection();};
            writer.write((bytes,count)->{archiveCheck.check();response.write(bytes,count);},archiveCheck);
        }finally{
            if(disconnectCheck!=null)disconnectCheck.cancel(false);
            synchronized(this){archiveInput=null;archiveCancellation=null;archiveBusy=false;}
        }
    }
    private void send(ToolsHttp.Request request,ToolsHttp.Response response)throws Exception {
        Download file = downloads.get(request.parameter("id"));
        if (file == null) throw new ToolsHttp.Failure(404, "文件不在本次分享中");
        checkSnapshot(file);
        String requested = request.header("Range");
        long[] range = ToolsHttp.range(requested, file.size);
        if (range == null) {
            response.bytes(416, "application/octet-stream", new byte[0], "Content-Range: bytes */" + file.size + "\r\n");
            return;
        }
        InputStream opened;
        try { opened = file.source.open(range[0]); }
        catch (IOException error) { throw new ToolsHttp.Failure(409, "原文件已变化或不可用，请让对方重新选择"); }
        try (InputStream input = opened) {
            if (input instanceof FileInputStream && ((FileInputStream)input).getChannel().size() != file.size)
                throw new ToolsHttp.Failure(409, "原文件已变化，请让对方重新选择");
            long left = Math.max(0, range[1] - range[0] + 1);
            String headers = "Content-Disposition: attachment; filename*=UTF-8''" + ToolsHttp.encodeDownloadName(file.name)
                    + "\r\nAccept-Ranges: bytes\r\n";
            if (!requested.isEmpty()) headers += "Content-Range: bytes " + range[0] + "-" + range[1] + "/" + file.size + "\r\n";
            check();
            response.begin(requested.isEmpty() ? 200 : 206, "application/octet-stream", left, headers);
            if (request.method.equals("HEAD")) return;
            byte[] buffer = new byte[262144];
            while (left > 0) {
                check();
                int count = input.read(buffer, 0, (int)Math.min(left, buffer.length));
                if (count < 0) throw new EOFException();
                response.write(buffer, count);
                left -= count;
            }
        }
    }
    StopReason endReason() {
        if (!neverExpires && deadline - System.nanoTime() <= 0) return StopReason.EXPIRED;
        return endReason;
    }

    void requestStop() {
        requestStop(StopReason.MANUAL);
    }

    void requestStop(StopReason reason) {
        if (!stopping) endReason = reason;
        stopping = true;
        clearTexts();
        List<Upload> current;
        synchronized (this) { current = new ArrayList<>(uploads.values()); }
        for (Upload upload : current) {
            LanNode.Transfer task = upload.saveTask;
            if (task != null) task.close();
        }
    }
    void closeAsync(){Thread cleanup=new Thread(this::close,"feiq-guest-close");cleanup.setDaemon(true);cleanup.start();}
    void onClosed(Runnable callback) {
        synchronized (this) {
            if (!cleaned) {
                closedCallback = callback;
                return;
            }
        }
        callback.run();
    }
    @Override public void close() {
        requestStop();
        List<Upload> pending;InputStream input;CancellationSignal cancellation;
        synchronized(this){if(closed)return;closed=true;pending=new ArrayList<>(uploads.values());input=archiveInput;archiveInput=null;cancellation=archiveCancellation;}
        try {
        if(cancellation!=null)cancellation.cancel();
        clearTexts();
        http.close();expiry.shutdownNow();
        if(input!=null)try{input.close();}catch(IOException error){cleanupError="打包读取关闭失败："+error.getMessage();}
        for (Upload upload : pending) synchronized (upload) {
            try {
                closeUpload(upload, false);
                if (!upload.saving) cleanUnregistered(upload);
            } catch (IOException e) { cleanupError = "未完成文件清理失败：" + e.getMessage(); }
        }
        } finally {
            Runnable callback;
            synchronized (this) {
                cleaned = true;
                callback = closedCallback;
                closedCallback = null;
            }
            if (callback != null) callback.run();
        }
    }
}
