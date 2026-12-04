package org.feiqlight.android;

import android.app.KeyguardManager;
import android.content.*;
import android.os.SystemClock;
import android.net.Uri;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.*;

/** 同步意愿按证书保存，内容只暂存在内存；网络发送不占用发现和文件队列。 */
final class ClipboardSync implements AutoCloseable {
    private final ChatService service;
    private final ExecutorService sender=Executors.newSingleThreadExecutor();
    private final Set<String> attempted=new HashSet<>();
    private final Set<String> delivered=new HashSet<>();
    private Set<String> online=new HashSet<>();
    private LanNode previousNode;
    private ClipboardManager clipboard;
    private String lastHash,pending;
    private byte[] pendingImage;
    private String lastImageSource;
    private Uri receivedImageUri;
    private boolean lastReceivedImage;
    private long expires;
    private volatile int revision;
    private volatile boolean closed;
    private boolean busy;
    private final ClipboardManager.OnPrimaryClipChangedListener listener=this::readCurrent;
    private final Runnable tick=new Runnable(){public void run(){if(closed)return;sendPending();service.main.postDelayed(this,1000);}};

    ClipboardSync(ChatService service){this.service=service;}
    void start(){clipboard=service.getSystemService(ClipboardManager.class);if(clipboard!=null)clipboard.addPrimaryClipChangedListener(listener);service.main.post(tick);}
    private SharedPreferences prefs(){return service.getSharedPreferences("settings",0);}
    private static String key(LanNode.Peer peer){return peer.deviceId+"|"+peer.fingerprint;}
    boolean enabled(LanNode.Peer peer){return peer!=null&&peer.deviceId!=null&&peer.fingerprint!=null&&prefs().getStringSet("clipboard_sync_peers",Collections.emptySet()).contains(key(peer));}
    boolean anyEnabled(){return !prefs().getStringSet("clipboard_sync_peers",Collections.emptySet()).isEmpty();}
    void setEnabled(LanNode.Peer peer,boolean enabled)throws IOException {
        LanNode node=service.node;
        if(enabled&&(node==null||!node.isPeerTrusted(peer)))throw new IOException("请先连接并与此设备完成配对，再开启同步");
        Set<String> previous=new HashSet<>(prefs().getStringSet("clipboard_sync_peers",Collections.emptySet()));
        Set<String> peers=new HashSet<>(previous);
        if(enabled)peers.add(key(peer));else peers.remove(key(peer));
        if(!prefs().edit().putStringSet("clipboard_sync_peers",peers).commit()){
            // commit 先改内存再写磁盘；失败也必须恢复内存授权，不能让错误提示留下新授权。
            boolean restored=prefs().edit().putStringSet("clipboard_sync_peers",previous).commit();
            throw new IOException(restored?"同步开关保存失败，已恢复原设置":"同步开关保存失败，已恢复本次开关；请检查存储空间后重试");
        }
        revision++;pending=null;pendingImage=null;attempted.clear();delivered.clear();lastHash=null;lastImageSource=null;receivedImageUri=null;lastReceivedImage=false;
        if(!enabled)service.shizukuClipboard.suspend();
        service.backgroundSettingsChanged();
        service.shizukuClipboard.stateChanged();
        if(node!=null)service.startService(new Intent(service,ChatService.class));
        if(enabled)readCurrent();
    }
    void received(String text){lastHash="text:"+SecureIdentity.hash(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));lastReceivedImage=false;pending=null;pendingImage=null;lastImageSource=null;receivedImageUri=null;revision++;attempted.clear();delivered.clear();}
    void receivedImage(byte[] png,Uri uri){lastHash="image:"+SecureIdentity.hash(png);lastReceivedImage=true;pending=null;pendingImage=null;receivedImageUri=uri;lastImageSource=null;revision++;attempted.clear();delivered.clear();}
    int revision(){return revision;}
    void cancelPending(){pending=null;pendingImage=null;revision++;attempted.clear();delivered.clear();}
    void readCurrent(){
        if(closed||clipboard==null||!anyEnabled()||!service.clipboardForeground())return;
        KeyguardManager keyguard=service.getSystemService(KeyguardManager.class);
        if(keyguard!=null&&keyguard.isKeyguardLocked())return;
        try {
            ClipData clip=clipboard.getPrimaryClip();
            if(clip==null){acceptText(null);return;}
            Uri uri=clip.getItemCount()>0?clip.getItemAt(0).getUri():null;
            if(uri!=null&&clip.getDescription().hasMimeType("image/*")) {
                if(uri.equals(receivedImageUri))return;
                String source=uri+"|"+clip.getDescription().getTimestamp();
                if(source.equals(lastImageSource))return;
                lastImageSource=source;pending=null;pendingImage=null;revision++;attempted.clear();int version=revision;
                sender.execute(()->{
                    if(closed||revision!=version)return;
                    try {
                        byte[] image=ClipboardImage.read(service.getContentResolver(),uri);
                        service.main.post(()->{if(!closed&&revision==version)acceptImage(image);});
                    } catch(IOException|SecurityException invalid) {
                        service.main.post(()->{if(!closed&&revision==version){lastHash=null;cancelPending();android.widget.Toast.makeText(service,"剪贴板图片未同步："+invalid.getMessage(),android.widget.Toast.LENGTH_LONG).show();}});
                    }
                });
                return;
            }
            CharSequence value=clip.getItemCount()>0?clip.getItemAt(0).getText():null;
            acceptText(value==null?null:value.toString());
        }catch(SecurityException unavailable){ /* 返回拥有焦点的应用窗口后再次检查。 */ }
    }
    void acceptText(String text){
        if(closed||!anyEnabled())return;
        try {
            String hash=text==null?null:"text:"+SecureIdentity.hash(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if(Objects.equals(lastHash,hash))return;
            lastHash=hash;lastReceivedImage=false;pending=null;pendingImage=null;lastImageSource=null;receivedImageUri=null;revision++;attempted.clear();delivered.clear();
            if(text==null||text.isEmpty())return;
            LanClipboard.encode(text);pending=text;expires=SystemClock.elapsedRealtime()+60000;
            sendPending();
        }catch(IOException invalid){android.widget.Toast.makeText(service,"剪贴板未同步："+invalid.getMessage(),android.widget.Toast.LENGTH_LONG).show();}
    }
    void acceptImage(byte[] png) {
        if(closed||!anyEnabled())return;
        try {
            LanClipboard.image(png);String hash="image:"+SecureIdentity.hash(png);
            if(hash.equals(lastHash)) {
                // 保留已成功设备，只让本机再次复制触发未确认项的重试。
                if(lastReceivedImage)return;
                attempted.clear();pending=null;pendingImage=png;expires=SystemClock.elapsedRealtime()+60000;sendPending();return;
            }
            lastHash=hash;lastReceivedImage=false;receivedImageUri=null;pending=null;pendingImage=png;revision++;attempted.clear();delivered.clear();
            expires=SystemClock.elapsedRealtime()+60000;sendPending();
        } catch(IOException invalid){cancelPending();android.widget.Toast.makeText(service,"剪贴板图片未同步："+invalid.getMessage(),android.widget.Toast.LENGTH_LONG).show();}
    }
    void rejectImage(String source,String reason) {
        String key="shizuku:"+source;
        if(key.equals(lastImageSource))return;
        lastImageSource=key;lastHash=null;cancelPending();
        android.widget.Toast.makeText(service,"剪贴板图片未同步："+reason,android.widget.Toast.LENGTH_LONG).show();
    }
    private void sendPending(){
        LanNode node=service.node;
        if(closed)return;
        if(node!=previousNode){attempted.clear();online.clear();previousNode=node;}
        if(SystemClock.elapsedRealtime()>=expires){pending=null;pendingImage=null;}
        if(node==null||pending==null&&pendingImage==null)return;
        List<LanNode.Peer> available=new ArrayList<>();Set<String> nowOnline=new HashSet<>();
        for(LanNode.Peer peer:node.peers())if(peer.online&&enabled(peer)&&node.isPeerTrusted(peer)){
            available.add(peer);nowOnline.add(key(peer));
            if(!online.contains(key(peer)))attempted.removeIf(value->value.startsWith(key(peer)+"|"));
        }
        online=nowOnline;
        if(busy)return;
        String text=pending;byte[] image=pendingImage;String sentHash=lastHash;int version=revision,epoch=node.transportEpoch();
        List<LanNode.Peer> peers=new ArrayList<>();
        for(LanNode.Peer peer:available)if(!delivered.contains(key(peer))&&attempted.add(key(peer)+"|"+epoch))peers.add(peer);
        if(peers.isEmpty())return;
        busy=true;
        sender.execute(()->{
            try {
                for(LanNode.Peer peer:peers){
                    BooleanSupplier current=()->!closed&&revision==version&&node==service.node&&epoch==node.transportEpoch()&&SystemClock.elapsedRealtime()<expires&&enabled(peer);
                    if(!current.getAsBoolean())break;
                    try {
                        String result=image==null?LanClipboard.push(node,peer,text,current):LanClipboard.pushImage(node,peer,image,current);
                        if("OK".equals(result)||"PENDING".equals(result))service.main.post(()->{if(!closed&&Objects.equals(lastHash,sentHash))delivered.add(key(peer));});
                        if(!"OK".equals(result))service.main.post(()->{if(current.getAsBoolean())android.widget.Toast.makeText(service,peer.name+"："+ClipboardInbox.resultText(result),android.widget.Toast.LENGTH_LONG).show();});
                    }catch(CancellationException canceled){break;}
                    catch(IOException failure){service.main.post(()->{if(current.getAsBoolean())android.widget.Toast.makeText(service,peer.name+" 的剪贴板未同步："+failure.getMessage(),android.widget.Toast.LENGTH_LONG).show();});}
                }
            }finally{service.main.post(()->{busy=false;});}
        });
    }
    @Override public void close(){closed=true;revision++;pending=null;pendingImage=null;service.main.removeCallbacks(tick);if(clipboard!=null)clipboard.removePrimaryClipChangedListener(listener);sender.shutdownNow();}
}
