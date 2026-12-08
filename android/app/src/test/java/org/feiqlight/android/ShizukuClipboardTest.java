package org.feiqlight.android;

import android.content.*;
import android.content.pm.*;
import android.os.*;
import org.feiqlight.android.core.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowBinder;
import org.robolectric.shadows.ShadowProcess;
import rikka.shizuku.Shizuku;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,shadows=ShizukuClipboardTest.ShizukuApi.class,instrumentedPackages={"rikka.shizuku"})
public class ShizukuClipboardTest {
    @Implements(value=Shizuku.class,isInAndroidSdk=false)
    public static class ShizukuApi {
        static boolean running=true,authorized=true;
        static int binds,unbinds;
        static ServiceConnection connection;
        static Shizuku.OnBinderReceivedListener received;
        static Shizuku.OnBinderDeadListener dead;
        @Implementation protected static boolean pingBinder(){return running;}
        @Implementation protected static int getVersion(){return 13;}
        @Implementation protected static int checkSelfPermission(){return authorized?PackageManager.PERMISSION_GRANTED:PackageManager.PERMISSION_DENIED;}
        @Implementation protected static void addBinderReceivedListener(Shizuku.OnBinderReceivedListener listener,Handler handler){received=listener;}
        @Implementation protected static void addBinderDeadListener(Shizuku.OnBinderDeadListener listener,Handler handler){dead=listener;}
        @Implementation protected static boolean removeBinderReceivedListener(Shizuku.OnBinderReceivedListener listener){return true;}
        @Implementation protected static boolean removeBinderDeadListener(Shizuku.OnBinderDeadListener listener){return true;}
        @Implementation protected static void bindUserService(Shizuku.UserServiceArgs args,ServiceConnection value){binds++;connection=value;}
        @Implementation protected static void unbindUserService(Shizuku.UserServiceArgs args,ServiceConnection value,boolean remove){unbinds++;}
    }
    static class Reader extends IClipboardReader.Stub {
        String problem,text;int reads;
        @Override public String initializationError(){return problem;}
        @Override public String readText()throws RemoteException {reads++;return text;}
        @Override public Bundle readContent(String previousImageSource)throws RemoteException {Bundle result=new Bundle();result.putString("text",readText());return result;}
        @Override public void destroy(){}
    }
    private ServiceController<ChatService> controller;
    private ChatService service;
    private LanNode node;
    @Before public void setup()throws Exception {
        ShizukuApi.running=true;ShizukuApi.authorized=true;ShizukuApi.binds=ShizukuApi.unbinds=0;ShizukuApi.connection=null;
        controller=Robolectric.buildService(ChatService.class).create();service=controller.get();
        node=new LanNode(TestPorts.chat(),true,"clipboard-test","test","测试","",new LanNode.Listener(){public void peersChanged(){}public void error(String value){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){}});
        node.start();service.node=node;
        service.getSharedPreferences("settings",0).edit().putStringSet("clipboard_sync_peers",Collections.singleton("test|fingerprint")).commit();
    }
    @After public void teardown(){service.node=null;controller.destroy();node.close();}
    private void tick(long milliseconds){Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(milliseconds));}
    private void await(BooleanSupplier condition)throws Exception {
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        while(!condition.getAsBoolean()&&System.nanoTime()<end){tick(10);Thread.sleep(5);}
        assertTrue("等待回调超时",condition.getAsBoolean());
    }
    private void connect(Reader reader)throws Exception {
        ShizukuApi.connection.onServiceConnected(new ComponentName(service,ClipboardUserService.class),reader);
        await(()->!service.shizukuClipboard.status().contains("正在连接"));
    }
    @Test public void timeoutsReconnectWithBackoffAndInitializationErrorsRemainVisible()throws Exception {
        service.shizukuClipboard.setEnabled(true);assertEquals(1,ShizukuApi.binds);
        tick(15500);assertTrue(service.shizukuClipboard.status().contains("超时"));assertTrue(service.shizukuClipboard.status().contains("自动重连"));
        tick(1000);assertEquals(1,ShizukuApi.binds);tick(1000);assertEquals(2,ShizukuApi.binds);
        tick(15500);assertTrue(service.shizukuClipboard.status().contains("超时"));
        tick(1500);assertEquals(2,ShizukuApi.binds);tick(1500);assertEquals(3,ShizukuApi.binds);
        Reader failed=new Reader();failed.problem="后台读取初始化失败（测试）";connect(failed);
        assertEquals(failed.problem,service.shizukuClipboard.status());assertEquals(0,failed.reads);
        tick(30000);assertEquals(3,ShizukuApi.binds);
        service.shizukuClipboard.requestPermission();connect(new Reader());assertTrue(service.shizukuClipboard.status().startsWith("已授权"));
    }
    @Test public void disconnectAutomaticallyReconnectsAndOldCallbacksCannotReplaceCurrentConnection()throws Exception {
        service.shizukuClipboard.setEnabled(true);ServiceConnection old=ShizukuApi.connection;connect(new Reader());
        old.onServiceDisconnected(null);assertTrue(service.shizukuClipboard.status().contains("正在自动重连"));
        tick(1000);assertEquals("断开后立即重连应等待退避",1,ShizukuApi.binds);
        tick(1500);assertEquals(2,ShizukuApi.binds);Reader current=new Reader();connect(current);
        old.onServiceDisconnected(null);old.onServiceConnected(null,new Reader());
        assertTrue(service.shizukuClipboard.status().startsWith("已授权"));assertEquals(2,ShizukuApi.binds);
        service.shizukuClipboard.setEnabled(false);ShizukuApi.connection.onServiceConnected(null,new Reader());
        tick(2000);assertTrue(service.shizukuClipboard.status().startsWith("已关闭"));assertEquals(2,ShizukuApi.binds);
        ShizukuApi.connection=null;
    }
    @Test public void revokedPermissionAndNetworkSuspendDiscardPendingRead()throws Exception {
        CountDownLatch started=new CountDownLatch(1),finish=new CountDownLatch(1);
        Reader slow=new Reader(){@Override public String readText(){reads++;started.countDown();try{finish.await(5,TimeUnit.SECONDS);}catch(InterruptedException stopped){Thread.currentThread().interrupt();}return "过期合成文本";}};
        service.shizukuClipboard.setEnabled(true);connect(slow);tick(1000);assertTrue(started.await(5,TimeUnit.SECONDS));
        service.shizukuClipboard.suspend();ShizukuApi.authorized=false;int revision=service.clipboardSync.revision();
        finish.countDown();tick(1000);Thread.sleep(50);tick(1000);
        assertEquals(revision,service.clipboardSync.revision());assertTrue(service.shizukuClipboard.status().contains("等待 Shizuku 授权"));
        ShizukuApi.authorized=true;tick(1000);connect(new Reader());assertEquals(2,ShizukuApi.binds);
    }
    @Test public void binderDeathRestoresAutomaticallyAndManualDisconnectStopsRebinding()throws Exception {
        service.shizukuClipboard.setEnabled(true);connect(new Reader());
        ShizukuApi.running=false;ShizukuApi.dead.onBinderDead();tick(30000);assertEquals(1,ShizukuApi.binds);
        assertTrue(service.shizukuClipboard.status().contains("等待 Shizuku"));
        ShizukuApi.running=true;ShizukuApi.received.onBinderReceived();assertEquals(2,ShizukuApi.binds);connect(new Reader());
        ShizukuApi.connection.onServiceDisconnected(null);service.disconnecting=true;tick(30000);assertEquals(2,ShizukuApi.binds);
        service.disconnecting=false;service.shizukuClipboard.stateChanged();tick(1000);assertEquals(3,ShizukuApi.binds);connect(new Reader());
        ShizukuApi.connection.onServiceDisconnected(null);service.shizukuClipboard.setEnabled(false);tick(30000);assertEquals(3,ShizukuApi.binds);
    }
    @Test public void deadReaderReconnectsAndDoesNotReuseFailedBinder()throws Exception {
        Reader failing=new Reader(){@Override public String readText()throws RemoteException {reads++;throw new DeadObjectException();}};
        service.shizukuClipboard.setEnabled(true);connect(failing);tick(1000);
        await(()->service.shizukuClipboard.status().contains("自动重连"));
        tick(2500);assertEquals(2,ShizukuApi.binds);connect(new Reader());
        assertTrue(service.shizukuClipboard.status().startsWith("已授权"));assertEquals(1,failing.reads);
    }
    @Test public void frozenReadTimesOutAndLateFinallyCannotClearNewBusyState()throws Exception {
        CountDownLatch oldStarted=new CountDownLatch(1),oldRelease=new CountDownLatch(1),freshStarted=new CountDownLatch(1),freshRelease=new CountDownLatch(1);
        Reader old=new Reader(){public String readText(){oldStarted.countDown();while(oldRelease.getCount()>0)try{oldRelease.await();}catch(InterruptedException ignored){}return "old";}};
        Reader fresh=new Reader(){public String readText(){freshStarted.countDown();try{freshRelease.await(5,TimeUnit.SECONDS);}catch(InterruptedException ignored){}return null;}};
        try {
            service.shizukuClipboard.setEnabled(true);connect(old);tick(1000);assertTrue(oldStarted.await(2,TimeUnit.SECONDS));tick(5500);assertTrue(service.shizukuClipboard.status().contains("响应超时"));tick(2500);connect(fresh);tick(1000);assertTrue(freshStarted.await(2,TimeUnit.SECONDS));
            oldRelease.countDown();Thread.sleep(30);tick(20);java.lang.reflect.Field busy=ShizukuClipboard.class.getDeclaredField("busy");busy.setAccessible(true);assertTrue("旧读取finally清掉新busy",busy.getBoolean(service.shizukuClipboard));
            service.shizukuClipboard.setEnabled(false);java.lang.reflect.Field poll=ShizukuClipboard.class.getDeclaredField("poll");poll.setAccessible(true);assertFalse(service.main.hasCallbacks((Runnable)poll.get(service.shizukuClipboard)));
        }finally{oldRelease.countDown();freshRelease.countDown();}
    }
    @Test public void successfulReadResetsConsecutiveTimeoutsAndBinderRebuildsStoppedWorker() throws Exception {
        service.shizukuClipboard.setEnabled(true);
        Reader reader = new Reader();
        connect(reader);
        java.lang.reflect.Field count = ShizukuClipboard.class.getDeclaredField("timedOutWorkers");
        count.setAccessible(true);
        count.setInt(service.shizukuClipboard, 2);
        tick(1000);
        await(() -> {
            try { return reader.reads > 0 && count.getInt(service.shizukuClipboard) == 0; }
            catch (IllegalAccessException error) { throw new AssertionError(error); }
        });
        java.lang.reflect.Field workerField = ShizukuClipboard.class.getDeclaredField("worker");
        workerField.setAccessible(true);
        ExecutorService worker = (ExecutorService) workerField.get(service.shizukuClipboard);
        worker.shutdownNow();
        assertTrue(worker.awaitTermination(2, TimeUnit.SECONDS));
        count.setInt(service.shizukuClipboard, 3);
        int previous = ShizukuApi.binds;
        ShizukuApi.received.onBinderReceived();
        assertEquals(previous + 1, ShizukuApi.binds);
        assertEquals(0, count.getInt(service.shizukuClipboard));
        assertNotSame(worker, workerField.get(service.shizukuClipboard));
        connect(new Reader());
        assertTrue(service.shizukuClipboard.status().startsWith("已授权"));
        count.setInt(service.shizukuClipboard, 2);
        service.shizukuClipboard.requestPermission();
        assertEquals(0, count.getInt(service.shizukuClipboard));
    }

    @Test public void threeStuckReadsStopAndLateWorkersMustExitBeforeBinderRecovery() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try {
            service.shizukuClipboard.setEnabled(true);
            for (int attempt = 0; attempt < 3; attempt++) {
                CountDownLatch entered = new CountDownLatch(1);
                Reader blocked = new Reader() {
                    @Override public String readText() {
                        entered.countDown();
                        while (release.getCount() > 0) {
                            try { release.await(); }
                            catch (InterruptedException ignored) { }
                        }
                        return null;
                    }
                };
                connect(blocked);
                tick(1000);
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                tick(5500);
                if (attempt < 2) tick(2500);
            }
            assertTrue(service.shizukuClipboard.status().contains("连续无响应"));
            int binds = ShizukuApi.binds;
            ShizukuApi.received.onBinderReceived();
            tick(1000);
            assertEquals("旧线程卡住时不能继续创建线程", binds, ShizukuApi.binds);
            release.countDown();
            await(() -> ShizukuApi.binds == binds + 1);
            connect(new Reader());
            assertTrue(service.shizukuClipboard.status().startsWith("已授权"));
        } finally { release.countDown(); }
    }
    @Test public void enablingAgainKeepsPendingReadCompletionAndClosedServiceRejectsChange()throws Exception {
        CountDownLatch started=new CountDownLatch(1),finish=new CountDownLatch(1);
        Reader slow=new Reader(){public String readText(){started.countDown();try{finish.await(5,TimeUnit.SECONDS);}catch(InterruptedException stopped){Thread.currentThread().interrupt();}return null;}};
        try {
            service.shizukuClipboard.setEnabled(true);connect(slow);tick(1000);assertTrue(started.await(2,TimeUnit.SECONDS));
            service.shizukuClipboard.setEnabled(true);finish.countDown();
            java.lang.reflect.Field busy=ShizukuClipboard.class.getDeclaredField("busy");busy.setAccessible(true);
            await(()->{try{return !busy.getBoolean(service.shizukuClipboard);}catch(IllegalAccessException error){throw new AssertionError(error);}});
            tick(5500);assertTrue(service.shizukuClipboard.status().startsWith("已授权"));assertEquals("重复启用导致不必要的超时重连",1,ShizukuApi.binds);
            service.shizukuClipboard.close();assertThrows(java.io.IOException.class,()->service.shizukuClipboard.setEnabled(true));
        }finally{finish.countDown();}
    }
    @Test public void frozenInitializationTimesOutAndLateResultCannotReplaceRecoveredReader()throws Exception {
        CountDownLatch started=new CountDownLatch(1),release=new CountDownLatch(1);
        Reader frozen=new Reader(){public String initializationError(){started.countDown();while(release.getCount()>0)try{release.await();}catch(InterruptedException ignored){}return "过期初始化错误";}};
        try {
            service.shizukuClipboard.setEnabled(true);ServiceConnection previous=ShizukuApi.connection;
            previous.onServiceConnected(null,frozen);assertTrue(started.await(2,TimeUnit.SECONDS));tick(5500);assertTrue(service.shizukuClipboard.status().contains("响应超时"));
            tick(2500);assertEquals(2,ShizukuApi.binds);connect(new Reader());release.countDown();Thread.sleep(30);tick(50);
            assertTrue(service.shizukuClipboard.status().startsWith("已授权"));assertEquals(0,frozen.reads);
        }finally{release.countDown();}
    }
    @Test public void platformManagerPreservesCallerRestrictionAndTextLimit()throws Exception {
        int owner=11000;ShadowProcess.setUid(2000);ShadowBinder.setCallingUid(owner);
        Context context=new ContextWrapper(RuntimeEnvironment.getApplication()){
            @Override public ApplicationInfo getApplicationInfo(){ApplicationInfo info=new ApplicationInfo(super.getApplicationInfo());info.uid=owner;return info;}
            @Override public Context createPackageContext(String name,int flags){assertEquals("com.android.shell",name);return getBaseContext();}
        };
        ClipboardUserService reader=new ClipboardUserService(context);assertNull(reader.initializationError());
        java.lang.reflect.Field field=ClipboardUserService.class.getDeclaredField("clipboard");field.setAccessible(true);
        ClipboardManager clipboard=(ClipboardManager)field.get(reader);
        clipboard.setPrimaryClip(ClipData.newPlainText("test","中文 English 😀\n多行"));assertEquals("中文 English 😀\n多行",reader.readText());
        clipboard.setPrimaryClip(ClipData.newPlainText("test","x".repeat(4001)));assertNull(reader.readText());
        clipboard.setPrimaryClip(ClipData.newRawUri("test",android.net.Uri.parse("content://example/test")));assertNull(reader.readText());
        android.net.Uri received = android.net.Uri.parse("content://" + context.getPackageName() + ".clipboard/received");
        clipboard.setPrimaryClip(new ClipData("received", new String[]{"image/png"}, new ClipData.Item(received)));
        Bundle ownImage = reader.readContent(null);
        assertTrue("不得通过 shell 读取本应用接收图片", ownImage.getBoolean("unchanged"));
        assertFalse(ownImage.containsKey("image_error"));
        assertFalse(ownImage.containsKey("image"));
        ShadowBinder.setCallingUid(owner+1);assertThrows(SecurityException.class,reader::readText);assertThrows(SecurityException.class,reader::initializationError);
    }
    @Test public void receivedImageErrorFromOldReaderDoesNotClearDeduplication() throws Exception {
        android.net.Uri received = android.net.Uri.parse("content://" + service.getPackageName() + ".clipboard/received");
        Reader reader = new Reader() {
            @Override public Bundle readContent(String previous) {
                reads++;
                Bundle content = new Bundle();
                content.putString("source", received + "|" + System.currentTimeMillis());
                content.putLong("timestamp", System.currentTimeMillis());
                content.putString("image_error", "打开只读图片失败（SecurityException）");
                return content;
            }
        };
        service.shizukuClipboard.setEnabled(true);
        connect(reader);
        service.clipboardSync.receivedImage(new byte[]{1, 2, 3}, received);
        int revision = service.clipboardSync.revision();
        String status = service.clipboardSync.status();
        tick(1000);
        await(() -> reader.reads > 0);
        tick(100);
        assertEquals(revision, service.clipboardSync.revision());
        assertEquals(status, service.clipboardSync.status());
        java.lang.reflect.Field hash = ClipboardSync.class.getDeclaredField("lastHash");
        hash.setAccessible(true);
        assertNotNull(hash.get(service.clipboardSync));
    }
    @Test public void platformInitializationFailureIsReportedWithoutCrashingBinder()throws Exception {
        int owner=11000;ShadowProcess.setUid(10000);ShadowBinder.setCallingUid(owner);
        Context context=new ContextWrapper(RuntimeEnvironment.getApplication()){
            @Override public ApplicationInfo getApplicationInfo(){ApplicationInfo info=new ApplicationInfo(super.getApplicationInfo());info.uid=owner;return info;}
        };
        ClipboardUserService reader=new ClipboardUserService(context);
        assertTrue(reader.initializationError().contains("IllegalStateException"));
        IllegalStateException error=assertThrows(IllegalStateException.class,reader::readText);
        assertTrue(error.getMessage().contains("IllegalStateException"));
        Parcel data=Parcel.obtain(),reply=Parcel.obtain();
        try {
            data.writeInterfaceToken(IClipboardReader.DESCRIPTOR);
            data.setDataPosition(0);
            IllegalStateException transacted=assertThrows(IllegalStateException.class,()->reader.onTransact(IClipboardReader.Stub.TRANSACTION_readText,data,reply,0));
            assertTrue(transacted.getMessage().contains("IllegalStateException"));
            reply.writeException(transacted);
            reply.setDataPosition(0);
            IllegalStateException remote=assertThrows(IllegalStateException.class,reply::readException);
            assertTrue(remote.getMessage().contains("IllegalStateException"));
        }finally{data.recycle();reply.recycle();}
    }
    static final class VivoStyleClipboard {
        ClipData clip;
        String lastPkg;
        int lastUser;
        public ClipData getPrimaryClip(String pkg,String attr,String extra1,String extra2,int userId,int deviceId,boolean userTriggered){
            lastPkg=pkg;lastUser=userId;return clip;
        }
    }
    @Test public void dynamicDirectClipboardSupportsVendorSevenArgSignature()throws Exception {
        VivoStyleClipboard fake=new VivoStyleClipboard();
        fake.clip=ClipData.newPlainText("test","FeiQ-vivo-7arg");
        ClipboardUserService.DirectCall call=ClipboardUserService.resolveDirectCall(VivoStyleClipboard.class,0);
        assertNotNull(call);
        ClipData clip=(ClipData)call.method.invoke(fake,call.arguments);
        assertEquals("com.android.shell",fake.lastPkg);
        assertEquals(0,fake.lastUser);
        assertEquals("FeiQ-vivo-7arg",clip.getItemAt(0).getText().toString());
    }
    @Test public void readFailureStopsPollingUntilExplicitRetry()throws Exception {
        Reader failing=new Reader(){@Override public String readText(){reads++;throw new IllegalStateException("Shizuku 无法读取系统剪贴板：SecurityException");}};
        service.shizukuClipboard.setEnabled(true);connect(failing);tick(1000);
        await(()->service.shizukuClipboard.status().contains("SecurityException"));
        int readsAtFailure=failing.reads;
        tick(10000);assertEquals(readsAtFailure,failing.reads);assertEquals(1,ShizukuApi.binds);
        service.shizukuClipboard.requestPermission();assertEquals(2,ShizukuApi.binds);
        connect(new Reader());assertTrue(service.shizukuClipboard.status().startsWith("已授权"));
    }
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void imageDescriptorReadsWithoutBinderBytePayloadAndStopsAfterDisable()throws Exception {
        ClipboardImageProvider provider=Robolectric.buildContentProvider(ClipboardImageProvider.class).create().get();
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(service.getPackageName()+".clipboard",provider);
        byte[] png=ClipboardImageTest.png(0xffcc8844);android.net.Uri uri=ClipboardImageProvider.store(service,png);
        Reader imageReader=new Reader(){@Override public Bundle readContent(String previousImageSource)throws RemoteException {
            reads++;Bundle content=new Bundle();content.putString("source",uri.toString());
            content.putLong("timestamp", System.currentTimeMillis() + 1);
            try{content.putParcelable("image",provider.openFile(uri,"r"));}catch(java.io.FileNotFoundException error){throw new IllegalStateException(error);}
            return content;
        }};
        service.shizukuClipboard.setEnabled(true);connect(imageReader);tick(1000);
        java.lang.reflect.Field pending=ClipboardSync.class.getDeclaredField("pendingImage");pending.setAccessible(true);
        await(()->{try{return pending.get(service.clipboardSync)!=null;}catch(IllegalAccessException error){throw new AssertionError(error);}});
        assertArrayEquals(png,(byte[])pending.get(service.clipboardSync));service.shizukuClipboard.setEnabled(false);
        int reads=imageReader.reads;tick(4000);assertEquals(reads,imageReader.reads);assertNull(pending.get(service.clipboardSync));
    }
    static final class FakeProviderHolder {
        public final Object provider;
        FakeProviderHolder(Object provider){this.provider=provider;}
    }
    static final class FakeActivityManager {
        String acquiredAuthority,releasedAuthority;
        int acquiredUser,releasedUser;
        IBinder acquiredToken,releasedToken;
        Object provider;
        public FakeProviderHolder getContentProviderExternal(String name,int userId,IBinder token,String tag){
            acquiredAuthority=name;acquiredUser=userId;acquiredToken=token;return new FakeProviderHolder(provider);
        }
        public void removeContentProviderExternalAsUser(String name,IBinder token,int userId){
            releasedAuthority=name;releasedToken=token;releasedUser=userId;
        }
    }
    static final class ModernExternalProvider {
        String lastPackage,lastMode;
        android.net.Uri lastUri;
        ParcelFileDescriptor result;
        public String getType(android.content.AttributionSource source,android.net.Uri uri){return "image/png";}
        public ParcelFileDescriptor openFile(android.content.AttributionSource source,android.net.Uri uri,String mode){
            lastPackage=source.getPackageName();lastUri=uri;lastMode=mode;return result;
        }
    }
    static final class LegacyExternalProvider {
        String lastPackage,lastAttr,lastMode;
        android.net.Uri lastUri;
        IBinder lastToken;
        ParcelFileDescriptor result;
        public ParcelFileDescriptor openFile(String callingPkg,String attr,android.net.Uri uri,String mode,IBinder token){
            lastPackage=callingPkg;lastAttr=attr;lastUri=uri;lastMode=mode;lastToken=token;return result;
        }
    }
    @Test public void externalProviderHelpersInvokeReadOnlyOpenFileAndReleaseToken()throws Exception {
        java.io.File temp=java.io.File.createTempFile("clip-ext",".png",service.getCacheDir());
        try {
            ModernExternalProvider provider=new ModernExternalProvider();
            provider.result=ParcelFileDescriptor.open(temp,ParcelFileDescriptor.MODE_READ_ONLY);
            FakeActivityManager am=new FakeActivityManager();am.provider=provider;
            IBinder token=new Binder();android.net.Uri uri=android.net.Uri.parse("content://example.provider/img.png");
            Object holder=ClipboardUserService.acquireExternalProvider(am,"example.provider",0,token);
            assertNotNull(holder);assertEquals("example.provider",am.acquiredAuthority);assertSame(token,am.acquiredToken);
            assertEquals("image/png",ClipboardUserService.queryExternalType(provider,uri));
            ParcelFileDescriptor opened=ClipboardUserService.invokeExternalOpenFile(provider,uri,token);
            assertSame(provider.result,opened);assertEquals("com.android.shell",provider.lastPackage);assertEquals("r",provider.lastMode);assertEquals(uri,provider.lastUri);
            LegacyExternalProvider legacy=new LegacyExternalProvider();legacy.result=opened;
            assertSame(opened,ClipboardUserService.invokeExternalOpenFile(legacy,uri,token));
            assertEquals("com.android.shell",legacy.lastPackage);assertNull(legacy.lastAttr);assertEquals("r",legacy.lastMode);assertSame(token,legacy.lastToken);
            ClipboardUserService.releaseExternalProvider(am,"example.provider",token,0);
            assertEquals("example.provider",am.releasedAuthority);assertSame(token,am.releasedToken);
            if(opened!=null)opened.close();
        } finally {temp.delete();}
    }
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void invalidBackgroundImageSourceIsRememberedWithoutRepeatedDecoding()throws Exception {
        java.io.File invalid=java.io.File.createTempFile("clip-bad",".png",service.getCacheDir());
        try(java.io.FileOutputStream out=new java.io.FileOutputStream(invalid)){out.write(new byte[]{1,2,3,4});}
        java.util.concurrent.atomic.AtomicInteger opened=new java.util.concurrent.atomic.AtomicInteger();
        String source="content://example.provider/broken|123";
        Reader badReader=new Reader(){@Override public Bundle readContent(String previousImageSource)throws RemoteException {
            reads++;Bundle content=new Bundle();content.putString("source",source);
            if(source.equals(previousImageSource)){content.putBoolean("unchanged",true);return content;}
            opened.incrementAndGet();
            try{content.putParcelable("image",ParcelFileDescriptor.open(invalid,ParcelFileDescriptor.MODE_READ_ONLY));}
            catch(java.io.FileNotFoundException error){throw new IllegalStateException(error);}
            return content;
        }};
        try {
            service.shizukuClipboard.setEnabled(true);connect(badReader);tick(1000);
            await(()->opened.get()==1);
            tick(3500);
            assertEquals("解码失败的同一图片源不应被反复重新读取",1,opened.get());
        } finally {invalid.delete();}
    }
}
