package org.feiqlight.android;

import android.app.KeyguardManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import java.io.IOException;
import java.util.concurrent.*;
import rikka.shizuku.Shizuku;

/** 授权只由设置页请求；连接服务负责绑定与停止，后台结果复核内容代次和权限。 */
final class ShizukuClipboard implements AutoCloseable {
    static final String SETTING="clipboard_shizuku";
    static final int REQUEST=7391;
    private final ChatService service;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private IClipboardReader reader;
    private Shizuku.UserServiceArgs args;
    private boolean bound,busy,closed;
    private int generation;
    private long bindingSince;
    private String error;
    private final Shizuku.OnBinderReceivedListener received=()->{error=null;refresh();};
    private final Shizuku.OnBinderDeadListener dead;
    private final ServiceConnection connection=new ServiceConnection(){
        public void onServiceConnected(ComponentName name,IBinder binder){
            if(closed||!enabled()||!bound){release();return;}
            reader=IClipboardReader.Stub.asInterface(binder);error=null;
        }
        public void onServiceDisconnected(ComponentName name){generation++;reader=null;bound=false;service.clipboardSync.cancelPending();}
    };
    private final Runnable poll=new Runnable(){public void run(){if(closed)return;refresh();service.main.postDelayed(this,900);}};
    ShizukuClipboard(ChatService service){this.service=service;dead=()->{generation++;reader=null;bound=false;error=null;service.clipboardSync.cancelPending();};}
    void start(){
        args=new Shizuku.UserServiceArgs(new ComponentName(service,ClipboardUserService.class)).tag("clipboard-"+android.os.Process.myUid()).version(2).daemon(false).processNameSuffix("clipboard_reader");
        Shizuku.addBinderReceivedListener(received,service.main);Shizuku.addBinderDeadListener(dead,service.main);service.main.post(poll);
    }
    boolean enabled(){return service.getSharedPreferences("settings",0).getBoolean(SETTING,false);}
    void suspend(){release();service.clipboardSync.cancelPending();}
    boolean running(){try{return Shizuku.pingBinder()&&Shizuku.getVersion()>=13;}catch(RuntimeException unavailable){return false;}}
    boolean authorized(){try{return running()&&Shizuku.checkSelfPermission()==PackageManager.PERMISSION_GRANTED;}catch(RuntimeException unavailable){return false;}}
    void setEnabled(boolean enabled)throws IOException {
        SharedPreferences prefs=service.getSharedPreferences("settings",0);boolean previous=enabled();
        if(!prefs.edit().putBoolean(SETTING,enabled).commit()){prefs.edit().putBoolean(SETTING,previous).commit();throw new IOException("后台读取开关保存失败，已恢复原设置");}
        generation++;error=null;if(!enabled){service.clipboardSync.cancelPending();release();}else refresh();
    }
    void requestPermission(){
        if(!running())throw new IllegalStateException("请先安装并启动 Shizuku 13 或更高版本");
        error=null;
        if(authorized())refresh();else Shizuku.requestPermission(REQUEST);
    }
    String status(){
        if(!enabled())return "已关闭：手机复制后返回飞Q同步";
        if(!running())return "等待 Shizuku 启动（需要 13 或更高版本）";
        if(!authorized())return "等待 Shizuku 授权";
        if(error!=null)return error;
        if(service.node==null||!service.online())return "等待飞Q连接";
        if(!service.clipboardSync.anyEnabled())return "请先在联系人菜单开启剪贴板同步";
        return reader==null?"正在连接后台读取服务…":"已授权：后台复制可同步，锁屏时暂停";
    }
    private boolean active(){return !closed&&enabled()&&authorized()&&service.node!=null&&service.online()&&service.clipboardSync.anyEnabled();}
    private boolean unlocked(){KeyguardManager guard=service.getSystemService(KeyguardManager.class);return guard==null||!guard.isKeyguardLocked();}
    private void refresh(){
        if(!active()){if(bound||reader!=null)release();return;}
        if(error!=null)return;
        if(!bound){
            bound=true;bindingSince=SystemClock.elapsedRealtime();
            try{Shizuku.bindUserService(args,connection);}catch(RuntimeException failure){bound=false;error="后台读取启动失败，请重新授权后重试";}
            return;
        }
        if(reader==null){if(SystemClock.elapsedRealtime()-bindingSince>15000){release();error="后台读取连接超时，请确认 Shizuku 正在运行";}return;}
        if(!unlocked()){service.clipboardSync.cancelPending();return;}
        if(busy||service.clipboardForeground())return;
        final IClipboardReader source=reader;final int request=generation,revision=service.clipboardSync.revision();
        final org.feiqlight.android.core.LanNode node=service.node;final int transport=node.transportEpoch();busy=true;
        worker.execute(()->{
            try {String text=source.readText();service.main.post(()->{
                if(request==generation&&source==reader&&active()&&service.node==node&&transport==node.transportEpoch()&&unlocked()&&revision==service.clipboardSync.revision())service.clipboardSync.acceptText(text);
            });}
            catch(RemoteException|RuntimeException failure){service.main.post(()->{if(request==generation){release();error="后台读取失败，请检查 Shizuku 授权后重试";}});}
            finally{service.main.post(()->busy=false);}
        });
    }
    private void release(){
        generation++;reader=null;
        if(bound){bound=false;service.clipboardSync.cancelPending();try{if(Shizuku.pingBinder())Shizuku.unbindUserService(args,connection,true);}catch(RuntimeException failure){error="后台服务已失联，请在 Shizuku 中检查授权";}}
    }
    @Override public void close(){closed=true;service.main.removeCallbacks(poll);release();Shizuku.removeBinderReceivedListener(received);Shizuku.removeBinderDeadListener(dead);worker.shutdownNow();}
}
