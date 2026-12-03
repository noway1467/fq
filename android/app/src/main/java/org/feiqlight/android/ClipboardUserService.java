package org.feiqlight.android;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.AttributionSource;
import android.content.pm.PackageManager;
import android.os.*;
import java.lang.reflect.*;

/** 仅由用户授权的 Shizuku 进程调用系统剪贴板，不提供命令执行或跨用户读取接口。 */
public final class ClipboardUserService extends IClipboardReader.Stub {
    private final int ownerUid,userId;
    private final Context baseContext;
    private boolean initialized,preferDirect;
    private ClipboardManager clipboard;
    private Object directService;
    private Method directRead;
    private Object[] directArgs;
    private String startupError;

    public ClipboardUserService(Context context) {
        ownerUid=context.getApplicationInfo().uid;userId=ownerUid/100000;
        baseContext=context;
        try {
            // root 与 com.android.shell 的 UID 不匹配会使系统清空剪贴板；本专用进程降至 shell 身份读取。
            if(android.os.Process.myUid()==0){android.system.Os.setgid(2000);android.system.Os.setuid(2000);}
            if(android.os.Process.myUid()!=2000)throw new IllegalStateException("Shizuku 读取进程必须使用 shell 身份");
        }catch(android.system.ErrnoException|RuntimeException failure){
            android.util.Log.e("FeiQClipboard","后台剪贴板身份切换失败",failure);
            startupError="后台读取初始化失败（"+failure.getClass().getSimpleName()+"），请更新 Shizuku 后重试";
            initialized=true;
        }
    }
    private synchronized void ensureInitialized() {
        if(initialized)return;
        initialized=true;
        long identity=Binder.clearCallingIdentity();
        Throwable managerFailure=null;
        try {
            clipboard=createClipboardManager(baseContext);
        }catch(ReflectiveOperationException|PackageManager.NameNotFoundException|RuntimeException failure){
            managerFailure=failure instanceof InvocationTargetException&&failure.getCause()!=null?failure.getCause():failure;
        }
        try {
            initDirectReader();
        }catch(ReflectiveOperationException|RuntimeException ignored){ /* 单元测试或无 ServiceManager 时仅走 ClipboardManager。 */ }
        finally{Binder.restoreCallingIdentity(identity);}
        if(clipboard==null&&directRead==null){
            Throwable cause=managerFailure!=null?managerFailure:new IllegalStateException("剪贴板服务不可用");
            android.util.Log.e("FeiQClipboard","后台剪贴板初始化失败",cause);
            startupError="后台读取初始化失败（"+cause.getClass().getSimpleName()+"），请更新 Shizuku 后重试";
        }
    }
    private void initDirectReader()throws ReflectiveOperationException {
        IBinder binder=(IBinder)Class.forName("android.os.ServiceManager").getMethod("getService",String.class).invoke(null,"clipboard");
        if(binder==null)return;
        Object service=Class.forName("android.content.IClipboard$Stub").getMethod("asInterface",IBinder.class).invoke(null,binder);
        if(service==null)return;
        DirectCall call=resolveDirectCall(service.getClass(),userId);
        if(call!=null){directService=service;directRead=call.method;directArgs=call.arguments;}
    }
    static final class DirectCall {
        final Method method;
        final Object[] arguments;
        DirectCall(Method method,Object[] arguments){this.method=method;this.arguments=arguments;}
    }
    static DirectCall resolveDirectCall(Class<?> type,int userId) {
        Class<?>[][] standard={
                {String.class,String.class,int.class,int.class},
                {String.class,String.class,int.class},
                {String.class,int.class},
                {String.class}
        };
        Object[][] values={
                {"com.android.shell",null,userId,0},
                {"com.android.shell",null,userId},
                {"com.android.shell",userId},
                {"com.android.shell"}
        };
        for(int i=0;i<standard.length;i++){
            try {return new DirectCall(type.getMethod("getPrimaryClip",standard[i]),values[i]);}
            catch(NoSuchMethodException ignored){}
        }
        for(Method method:type.getMethods()){
            if(!"getPrimaryClip".equals(method.getName())||!ClipData.class.isAssignableFrom(method.getReturnType()))continue;
            Object[] built=buildArguments(method.getParameterTypes(),userId);
            if(built!=null)return new DirectCall(method,built);
        }
        return null;
    }
    private static Object[] buildArguments(Class<?>[] params,int userId) {
        Object[] args=new Object[params.length];
        boolean firstString=true,firstInt=true;
        for(int i=0;i<params.length;i++){
            Class<?> param=params[i];
            if(param==String.class){args[i]=firstString?"com.android.shell":null;firstString=false;}
            else if(param==int.class){args[i]=firstInt?userId:0;firstInt=false;}
            else if(param==boolean.class)args[i]=Boolean.FALSE;
            else if(param==long.class)args[i]=0L;
            else if(Build.VERSION.SDK_INT>=31&&param==AttributionSource.class)args[i]=new AttributionSource.Builder(2000).setPackageName("com.android.shell").build();
            else return null;
        }
        return firstString?null:args;
    }
    private static ClipboardManager createClipboardManager(Context context)throws ReflectiveOperationException,PackageManager.NameNotFoundException {
        Context packageContext=context.createPackageContext("com.android.shell",0);
        // 通过独立 App Context 重建 opPackageName、AttributionSource 与 ContentResolver，避免继承 systemContext 的 android 包名被厂商拦截。
        Context shellAppContext=createShellAppContext(packageContext);
        if(shellAppContext!=null){
            ClipboardManager manager=shellAppContext.getSystemService(ClipboardManager.class);
            if(manager!=null)return manager;
            packageContext=shellAppContext;
        }
        Context shell=new ShellContext(packageContext);
        try {
            return ClipboardManager.class.getConstructor(Context.class,Handler.class)
                    .newInstance(shell,new Handler(Looper.getMainLooper()));
        }catch(NoSuchMethodException fallback){
            ClipboardManager manager=shell.getSystemService(ClipboardManager.class);
            if(manager!=null)return manager;
            throw fallback;
        }
    }
    private static Context createShellAppContext(Context context) {
        Context current=context;
        while(current instanceof ContextWrapper){
            Context base=((ContextWrapper)current).getBaseContext();
            if(base==null||base==current)break;
            current=base;
        }
        if(current==null||!"android.app.ContextImpl".equals(current.getClass().getName()))return null;
        try {
            Class<?> implClass=current.getClass();
            Field threadField=implClass.getDeclaredField("mMainThread");threadField.setAccessible(true);
            Field packageField=implClass.getDeclaredField("mPackageInfo");packageField.setAccessible(true);
            Object mainThread=threadField.get(current),packageInfo=packageField.get(current);
            if(mainThread==null||packageInfo==null)return null;
            Context created=invokeCreateAppContext(implClass,mainThread,packageInfo);
            return created!=null&&(Build.VERSION.SDK_INT<29||"com.android.shell".equals(created.getOpPackageName()))?created:null;
        }catch(ReflectiveOperationException|RuntimeException ignored){return null;}
    }
    private static Context invokeCreateAppContext(Class<?> implClass,Object mainThread,Object packageInfo)throws ReflectiveOperationException {
        Class<?> threadClass=Class.forName("android.app.ActivityThread");
        Class<?> loadedApkClass=Class.forName("android.app.LoadedApk");
        try {
            Method create=implClass.getDeclaredMethod("createAppContext",threadClass,loadedApkClass,String.class);
            create.setAccessible(true);
            return (Context)create.invoke(null,mainThread,packageInfo,"com.android.shell");
        }catch(NoSuchMethodException older){
            Method create=implClass.getDeclaredMethod("createAppContext",threadClass,loadedApkClass);
            create.setAccessible(true);
            return (Context)create.invoke(null,mainThread,packageInfo);
        }
    }
    private static final class ShellContext extends ContextWrapper {
        ShellContext(Context base){super(base);}
        @Override public String getPackageName(){return "com.android.shell";}
        @Override public String getOpPackageName(){return "com.android.shell";}
        @Override public Context getApplicationContext(){return this;}
        @Override public String getAttributionTag(){return null;}
        @android.annotation.TargetApi(31)
        @Override public AttributionSource getAttributionSource(){return new AttributionSource.Builder(2000).setPackageName("com.android.shell").build();}
    }
    @Override public String initializationError(){
        if(Binder.getCallingUid()!=ownerUid)throw new SecurityException("仅允许所属飞Q进程读取");
        ensureInitialized();
        return startupError;
    }
    @Override public String readText() {
        if(Binder.getCallingUid()!=ownerUid)throw new SecurityException("仅允许所属飞Q进程读取");
        ensureInitialized();
        if(startupError!=null)throw new IllegalStateException(startupError);
        long identity=Binder.clearCallingIdentity();
        try {
            ClipData clip=readPrimaryClip();
            if(clip==null||clip.getItemCount()==0||clip.getItemAt(0).getText()==null)return null;
            CharSequence text=clip.getItemAt(0).getText();
            if(text.length()>4000)return null;
            return text.toString();
        }catch(RuntimeException|ReflectiveOperationException failure){
            Throwable cause=failure instanceof InvocationTargetException&&failure.getCause()!=null?failure.getCause():failure;
            android.util.Log.e("FeiQClipboard","后台剪贴板读取失败",cause);
            throw new IllegalStateException("Shizuku 无法读取系统剪贴板："+cause.getClass().getSimpleName());
        }
        finally{Binder.restoreCallingIdentity(identity);}
    }
    private ClipData readPrimaryClip()throws ReflectiveOperationException {
        if(!preferDirect&&clipboard!=null){
            try {return clipboard.getPrimaryClip();}
            catch(RuntimeException managerFailure){
                if(directRead==null)throw managerFailure;
                // 部分厂商 ClipboardManager 会经由 ContentResolver 查询设置，而 Shizuku 独立进程没有注册到 AMS；改走直连 IClipboard。
                ClipData clip=(ClipData)directRead.invoke(directService,directArgs);
                preferDirect=true;
                return clip;
            }
        }
        if(directRead!=null)return (ClipData)directRead.invoke(directService,directArgs);
        throw new IllegalStateException("剪贴板服务不可用");
    }
    @Override public void destroy(){int uid=Binder.getCallingUid();if(uid!=ownerUid&&uid!=0&&uid!=2000)throw new SecurityException("无权停止后台读取服务");System.exit(0);}
}
