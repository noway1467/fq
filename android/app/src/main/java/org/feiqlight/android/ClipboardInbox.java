package org.feiqlight.android;

import android.app.*;
import android.content.*;
import android.os.Build;
import android.os.SystemClock;
import android.widget.Toast;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.*;

final class ClipboardInbox implements LanClipboard.Receiver {
    static final String COPY="copy-lan-clipboard";
    private final ChatService service;
    private String pendingText,pendingToken;
    private BooleanSupplier pendingAuthorized;
    private long expires;
    ClipboardInbox(ChatService service){this.service=service;}

    @Override public String receive(LanNode.Peer peer,String text,BooleanSupplier authorized) {
        CompletableFuture<String> completed=new CompletableFuture<>();
        AtomicInteger state=new AtomicInteger();
        service.main.post(()->{
            if(!state.compareAndSet(0,1))return;
            String result="REJECTED";
            try {
                if(allowed(authorized)) {
                    if(service.clipboardForeground()) {
                        write(text);Toast.makeText(service,"已收到 "+peer.name+" 推送的剪贴板文本",Toast.LENGTH_SHORT).show();result="OK";
                    } else result=notifyPending(peer,text,authorized)?"PENDING":"REJECTED";
                }
            } catch(RuntimeException unavailable){result="REJECTED";}
            completed.complete(result);
        });
        try{return completed.get(4,TimeUnit.SECONDS);}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();state.compareAndSet(0,2);return "REJECTED";}
        catch(ExecutionException|TimeoutException unavailable){state.compareAndSet(0,2);return "REJECTED";}
    }
    private boolean allowed(BooleanSupplier authorized) {
        KeyguardManager keyguard=service.getSystemService(KeyguardManager.class);
        return service.getSharedPreferences("settings",0).getBoolean("allow_lan_clipboard_push",false)&&
                authorized.getAsBoolean()&&(keyguard==null||!keyguard.isKeyguardLocked());
    }
    private void write(String text) {
        ClipboardManager clipboard=service.getSystemService(ClipboardManager.class);
        if(clipboard==null)throw new IllegalStateException("剪贴板不可用");
        clipboard.setPrimaryClip(ClipData.newPlainText("飞Q手动推送",text));
    }
    private boolean notifyPending(LanNode.Peer peer,String text,BooleanSupplier authorized) {
        NotificationManager manager=service.getSystemService(NotificationManager.class);
        if(manager==null||!manager.areNotificationsEnabled())return false;
        NotificationChannel channel=manager.getNotificationChannel("messages");
        if(channel==null||channel.getImportance()==NotificationManager.IMPORTANCE_NONE)return false;
        if(Build.VERSION.SDK_INT>=28&&channel.getGroup()!=null){NotificationChannelGroup group=manager.getNotificationChannelGroup(channel.getGroup());if(group!=null&&group.isBlocked())return false;}
        if(Build.VERSION.SDK_INT>=33&&service.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return false;
        pendingText=text;pendingAuthorized=authorized;pendingToken=UUID.randomUUID().toString();expires=SystemClock.elapsedRealtime()+60000;
        String token=pendingToken;
        Intent intent=new Intent(service,MainActivity.class).setAction(COPY).putExtra("clipboard_token",token);
        PendingIntent open=PendingIntent.getActivity(service,43,intent,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        manager.notify(43,new Notification.Builder(service,"messages").setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(peer.name+" 推送了剪贴板文本").setContentText("点击复制到剪贴板，1 分钟内有效")
                .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(open).setAutoCancel(true).build());
        service.main.postDelayed(()->{if(token.equals(pendingToken))clear();},60000);
        return true;
    }
    void copyPending(Intent intent) {
        if(intent==null||!COPY.equals(intent.getAction()))return;
        String token=intent.getStringExtra("clipboard_token");intent.setAction(null);intent.removeExtra("clipboard_token");
        try {
            if(token==null||!token.equals(pendingToken)||SystemClock.elapsedRealtime()>=expires||pendingAuthorized==null||!allowed(pendingAuthorized)) {
                Toast.makeText(service,"推送已过期或接收权限已关闭，请让对方重新推送",Toast.LENGTH_SHORT).show();return;
            }
            write(pendingText);Toast.makeText(service,"已复制到剪贴板",Toast.LENGTH_SHORT).show();
        } catch(RuntimeException unavailable){Toast.makeText(service,"剪贴板不可用，请稍后重新推送",Toast.LENGTH_SHORT).show();}
        finally {clear();}
    }
    void clear() {
        pendingText=null;pendingToken=null;pendingAuthorized=null;
        NotificationManager manager=service.getSystemService(NotificationManager.class);if(manager!=null)manager.cancel(43);
    }
    static String resultText(String result) {
        if("OK".equals(result))return "已写入对方剪贴板";
        if("PENDING".equals(result))return "对方应用在后台，已通知对方点击复制";
        if("DISABLED".equals(result))return "对方未开启接收剪贴板推送";
        return "对方未写入剪贴板，请确认未锁屏且剪贴板可用";
    }
}
