package org.feiqlight.android;

import android.content.ClipData;
import android.content.Context;
import android.os.*;
import java.lang.reflect.*;

/** 仅由用户授权的 Shizuku 进程调用系统剪贴板，不提供命令执行或跨用户读取接口。 */
public final class ClipboardUserService extends IClipboardReader.Stub {
    private final int ownerUid,userId;
    private final Object clipboard;
    private final Method read;
    private final Object[] arguments;

    public ClipboardUserService(Context context)throws ReflectiveOperationException {
        ownerUid=context.getApplicationInfo().uid;userId=ownerUid/100000;
        // root 与 com.android.shell 的 UID 不匹配会使系统清空剪贴板；本专用进程降至 shell 身份读取。
        if(android.os.Process.myUid()==0)try{android.system.Os.setgid(2000);android.system.Os.setuid(2000);}catch(android.system.ErrnoException failure){throw new IllegalStateException("无法切换到 shell 剪贴板身份",failure);}
        if(android.os.Process.myUid()!=2000)throw new IllegalStateException("Shizuku 读取进程必须使用 shell 身份");
        IBinder binder=(IBinder)Class.forName("android.os.ServiceManager").getMethod("getService",String.class).invoke(null,"clipboard");
        if(binder==null)throw new IllegalStateException("系统剪贴板服务不可用");
        clipboard=Class.forName("android.content.IClipboard$Stub").getMethod("asInterface",IBinder.class).invoke(null,binder);
        Method selected=null;Object[] values=null;
        for(Method method:clipboard.getClass().getMethods())if(method.getName().equals("getPrimaryClip")){
            Class<?>[] types=method.getParameterTypes();
            if(java.util.Arrays.equals(types,new Class<?>[]{String.class})){selected=method;values=new Object[]{"com.android.shell"};}
            else if(java.util.Arrays.equals(types,new Class<?>[]{String.class,int.class})){selected=method;values=new Object[]{"com.android.shell",userId};}
            else if(java.util.Arrays.equals(types,new Class<?>[]{String.class,String.class,int.class})){selected=method;values=new Object[]{"com.android.shell",null,userId};}
            else if(java.util.Arrays.equals(types,new Class<?>[]{String.class,String.class,int.class,int.class})){selected=method;values=new Object[]{"com.android.shell",null,userId,0};}
        }
        if(selected==null)throw new NoSuchMethodException("当前系统剪贴板接口不受支持");
        selected.setAccessible(true);read=selected;arguments=values;
    }
    @Override public String readText()throws RemoteException {
        if(Binder.getCallingUid()!=ownerUid)throw new SecurityException("仅允许所属飞Q进程读取");
        long identity=Binder.clearCallingIdentity();
        try {
            ClipData clip=(ClipData)read.invoke(clipboard,arguments);
            if(clip==null||clip.getItemCount()==0||clip.getItemAt(0).getText()==null)return null;
            CharSequence text=clip.getItemAt(0).getText();
            if(text.length()>4000)return null;
            return text.toString();
        }catch(ReflectiveOperationException|RuntimeException failure){throw new RemoteException("Shizuku 无法读取系统剪贴板："+failure.getClass().getSimpleName());}
        finally{Binder.restoreCallingIdentity(identity);}
    }
    @Override public void destroy(){int uid=Binder.getCallingUid();if(uid!=ownerUid&&uid!=0&&uid!=2000)throw new SecurityException("无权停止后台读取服务");System.exit(0);}
}
