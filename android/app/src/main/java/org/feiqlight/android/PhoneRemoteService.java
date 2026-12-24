package org.feiqlight.android;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.graphics.*;
import android.hardware.display.*;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.*;
import android.os.*;
import android.util.DisplayMetrics;
import android.view.*;
import org.feiqlight.android.core.ToolsHttp;
import org.json.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** 系统授权的前台录屏服务；进程重启、锁屏或系统停止录屏后不自动恢复。 */
public final class PhoneRemoteService extends Service implements PhoneRemoteAccess.Backend {
    private static volatile PhoneRemoteService instance;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final Object frames=new Object(),confirmation=new Object();
    private HandlerThread captureThread;
    private Handler captureHandler;
    private MediaProjection projection;
    private MediaProjection.Callback projectionCallback;
    private int latestStartId;
    private VirtualDisplay display;
    private volatile ImageReader reader;
    private volatile PhoneRemoteAccess access;
    interface AccessFactory { PhoneRemoteAccess open(int port) throws java.io.IOException; }
    AccessFactory accessFactory = port -> new PhoneRemoteAccess(this, port, false, this);
    private CompletableFuture<Integer> approval;
    private String pendingAddress="";
    private final PhoneFrameEncoder encoder=new PhoneFrameEncoder();
    private Bitmap rawBitmap,croppedBitmap;
    private java.nio.ByteBuffer paddedBuffer;
    enum Lifecycle { IDLE, STARTING, RUNNING, STOPPING, DESTROYED }

    private int screenWidth,screenHeight,imageWidth,imageHeight,rotation;
    private long lastFrame;
    private long frameGeneration;
    private volatile Lifecycle lifecycle = Lifecycle.IDLE;
    private boolean receiverRegistered;

    private boolean isStopped() {
        Lifecycle current = lifecycle;
        return current == Lifecycle.STOPPING || current == Lifecycle.DESTROYED;
    }

    static PhoneRemoteService active() {
        PhoneRemoteService service = instance;
        return service == null || service.isStopped() ? null : service;
    }
    static void stopActive() {
        PhoneRemoteService service = instance;
        if (service != null) service.requestStop();
    }
    private synchronized void requestStop() {
        if (lifecycle == Lifecycle.DESTROYED) return;
        lifecycle = Lifecycle.STOPPING;
        synchronized (frames) {
            frameGeneration++;
            frames.notifyAll();
        }
        answer(false);
        if (access != null) access.close();
        int startId = latestStartId;
        main.post(() -> {
            if (lifecycle == Lifecycle.STOPPING && latestStartId == startId) stopSelfResult(startId);
        });
    }
    String code(){return access==null?"准备中":access.code();}
    String pendingAddress(){synchronized(confirmation){return pendingAddress;}}
    String connectedAddress(){return access==null?"":access.address();}
    void answer(boolean allowed){answer(allowed,false);}
    void answer(boolean allowed,boolean always){synchronized(confirmation){if(approval!=null)approval.complete(allowed?always?2:1:0);}}
    void forget()throws java.io.IOException{if(access!=null)access.forget();else new ToolsPairings(this).clearScope(true);answer(false);}
    private final BroadcastReceiver locked=new BroadcastReceiver(){@Override public void onReceive(Context c,Intent intent){stopActive();}};
    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (isStopped()) return;
            if (access != null) access.expire();
            if (getSystemService(KeyguardManager.class).isKeyguardLocked()) {
                stopActive();
                return;
            }
            updateNotification();
            main.postDelayed(this, 1000);
        }
    };
    @Override public void onCreate(){
        super.onCreate();instance=this;captureThread=new HandlerThread("phone-screen-capture");captureThread.start();captureHandler=new Handler(captureThread.getLooper());
        NotificationManager manager=getSystemService(NotificationManager.class);manager.createNotificationChannel(new NotificationChannel("phone-remote","手机远程控制",NotificationManager.IMPORTANCE_DEFAULT));
        IntentFilter filter=new IntentFilter(Intent.ACTION_SCREEN_OFF);
        if(Build.VERSION.SDK_INT>=33)registerReceiver(locked,filter,Context.RECEIVER_NOT_EXPORTED);else registerReceiver(locked,filter);receiverRegistered=true;
    }
    @Override public IBinder onBind(Intent intent){return null;}
    @Override public synchronized int onStartCommand(Intent intent, int flags, int startId) {
        if (lifecycle == Lifecycle.DESTROYED) return START_NOT_STICKY;
        latestStartId = startId;
        if (intent == null || "stop".equals(intent.getAction())) {
            requestStop();
            return START_NOT_STICKY;
        }
        if (lifecycle == Lifecycle.STOPPING) releaseCapture();
        else if (lifecycle == Lifecycle.RUNNING && projection != null) return START_NOT_STICKY;
        lifecycle = Lifecycle.STARTING;
        try {
            int port = ChatService.phoneRemotePort();
            if (!RemoteInputService.available()) throw new IllegalStateException("请先开启飞Q远控辅助服务");
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(41, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            else startForeground(41, notification());
            Intent result = Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra("projection", Intent.class)
                    : intent.getParcelableExtra("projection");
            if (result == null || intent.getIntExtra("result", 0) != Activity.RESULT_OK)
                throw new IllegalStateException("未获得系统录屏授权");
            projection = getSystemService(MediaProjectionManager.class).getMediaProjection(Activity.RESULT_OK, result);
            final MediaProjection owner = projection;
            projectionCallback = new MediaProjection.Callback() {
                @Override public void onStop() { if (projection == owner) requestStop(); }
                @Override public void onCapturedContentResize(int width, int height) {
                    if (width <= 0 || height <= 0 || isStopped() || projection != owner) return;
                    DisplayMetrics metrics = realMetrics();
                    // 单应用投屏坐标不等于整屏触摸坐标，拒绝继续控制，避免点到其他窗口。
                    if (width != metrics.widthPixels || height != metrics.heightPixels) {
                        android.util.Log.w("FeiQRemote", "录屏尺寸与屏幕不一致：" + width + "x" + height
                                + " / " + metrics.widthPixels + "x" + metrics.heightPixels);
                        requestStop();
                        return;
                    }
                    resize(width, height);
                }
            };
            projection.registerCallback(projectionCallback, main);
            DisplayMetrics metrics = realMetrics();
            resize(metrics.widthPixels, metrics.heightPixels);
            access = accessFactory.open(port);
            lifecycle = Lifecycle.RUNNING;
            main.post(heartbeat);
        } catch (Exception error) {
            android.util.Log.e("FeiQRemote", "手机远控启动失败", error);
            android.widget.Toast.makeText(this, I18n.dynamic("手机远控未开启：" + error.getMessage()), android.widget.Toast.LENGTH_LONG).show();
            requestStop();
        }
        return START_NOT_STICKY;
    }
    @SuppressWarnings("deprecation") private DisplayMetrics realMetrics(){DisplayMetrics metrics=new DisplayMetrics();getSystemService(WindowManager.class).getDefaultDisplay().getRealMetrics(metrics);return metrics;}
    private void resize(int width,int height){
        if(isStopped()||projection==null)return;
        float scale=Math.min(1f,1280f/Math.max(width,height));int w=Math.max(2,Math.round(width*scale)),h=Math.max(2,Math.round(height*scale));
        int orientation=getSystemService(WindowManager.class).getDefaultDisplay().getRotation();ImageReader old,source;
        synchronized(frames){
            if(reader!=null&&screenWidth==width&&screenHeight==height&&rotation==orientation)return;
            source=ImageReader.newInstance(w,h,PixelFormat.RGBA_8888,2);old=reader;reader=source;
            screenWidth=width;screenHeight=height;imageWidth=w;imageHeight=h;rotation=orientation;encoder.reset();frames.notifyAll();
        }
        source.setOnImageAvailableListener(value->readFrame(value,source,w,h,orientation),captureHandler);
        if(display==null)display=projection.createVirtualDisplay("飞Q手机远控",w,h,getResources().getDisplayMetrics().densityDpi,DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,source.getSurface(),null,main);
        else{display.resize(w,h,getResources().getDisplayMetrics().densityDpi);display.setSurface(source.getSurface());}
        if(old!=null)old.close();
    }
    private void readFrame(ImageReader value,ImageReader source,int width,int height,int orientation){
        try(Image image=value.acquireLatestImage()){
            if (image == null || isStopped() || reader != source
                    || SystemClock.elapsedRealtime() - lastFrame < 100) return;
            lastFrame = SystemClock.elapsedRealtime();
            Image.Plane plane=image.getPlanes()[0];int padded=plane.getRowStride()/plane.getPixelStride();
            if(rawBitmap==null||rawBitmap.getWidth()!=padded||rawBitmap.getHeight()!=height){if(rawBitmap!=null)rawBitmap.recycle();rawBitmap=Bitmap.createBitmap(padded,height,Bitmap.Config.ARGB_8888);paddedBuffer=null;}
            if(croppedBitmap==null||croppedBitmap.getWidth()!=width||croppedBitmap.getHeight()!=height){if(croppedBitmap!=null)croppedBitmap.recycle();croppedBitmap=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);}
            java.nio.ByteBuffer buffer=plane.getBuffer();
            if(buffer.remaining()<rawBitmap.getByteCount()){
                if(paddedBuffer==null)paddedBuffer=java.nio.ByteBuffer.allocate(rawBitmap.getByteCount());
                paddedBuffer.clear();paddedBuffer.put(buffer);paddedBuffer.rewind();buffer=paddedBuffer;
            }
            rawBitmap.copyPixelsFromBuffer(buffer);new Canvas(croppedBitmap).drawBitmap(rawBitmap,0,0,null);
            publishFrame(croppedBitmap, orientation, () -> reader == source && !isStopped());
        } catch (java.io.IOException | RuntimeException error) {
            main.post(() -> {
                if (reader != source || isStopped()) return;
                android.util.Log.e("FeiQRemote", "读取录屏帧失败", error);
                requestStop();
            });
        }
    }
    void publishFrame(Bitmap bitmap, int orientation, BooleanSupplier current) throws java.io.IOException {
        synchronized (frames) {
            if (!isStopped() && current.getAsBoolean()
                    && encoder.update(bitmap, orientation, () -> !isStopped() && current.getAsBoolean())) {
                frames.notifyAll();
            }
        }
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration config){super.onConfigurationChanged(config);DisplayMetrics metrics=realMetrics();resize(metrics.widthPixels,metrics.heightPixels);}
    @Override public byte[] capture() throws Exception {
        synchronized (frames) {
            long until = SystemClock.elapsedRealtime() + 3000;
            long generation = frameGeneration;
            while (!encoder.ready() && !isStopped() && generation == frameGeneration && SystemClock.elapsedRealtime() < until) {
                frames.wait(Math.max(1, until - SystemClock.elapsedRealtime()));
            }
            if (generation != frameGeneration) throw new ToolsHttp.Failure(503, "手机远控已停止");
            if (isStopped() || !encoder.ready()) throw new ToolsHttp.Failure(503, "手机画面尚未就绪");
            byte[] jpeg = encoder.capture();
            if (isStopped()) throw new ToolsHttp.Failure(503, "手机远控已停止");
            return jpeg;
        }
    }
    @Override public byte[] captureDelta(long since, BooleanSupplier authorized) throws Exception {
        synchronized (frames) {
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(!encoder.ready() ? 3000 : 300);
            long generation = frameGeneration;
            while (!isStopped() && generation == frameGeneration && authorized.getAsBoolean()
                    && (!encoder.ready() || since == encoder.sequence())) {
                long left = until - System.nanoTime();
                if (left <= 0) break;
                // 短等待周期也能及时发现会话撤销，不把旧帧交给下一次连接。
                frames.wait(Math.max(1, Math.min(75, TimeUnit.NANOSECONDS.toMillis(left))));
            }
            if (!authorized.getAsBoolean()) throw new ToolsHttp.Failure(401, "控制已停止");
            if (generation != frameGeneration) throw new ToolsHttp.Failure(503, "手机远控已停止");
            if (isStopped() || !encoder.ready()) throw new ToolsHttp.Failure(503, "手机画面尚未就绪");
            byte[] bytes = encoder.frame(since);
            if (!authorized.getAsBoolean()) throw new ToolsHttp.Failure(401, "控制已停止");
            if (isStopped()) throw new ToolsHttp.Failure(503, "手机远控已停止");
            return bytes;
        }
    }
    @Override public void clipboard(String text, BooleanSupplier authorized) throws Exception {
        CompletableFuture<Void> result = new CompletableFuture<>();
        Runnable action = () -> {
            if (result.isDone()) return;
            try {
                if (isStopped() || !authorized.getAsBoolean()
                        || getSystemService(KeyguardManager.class).isKeyguardLocked()) {
                    throw new ToolsHttp.Failure(403, "手机远控已停止或屏幕已锁定");
                }
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("飞Q远控", text));
                android.widget.Toast.makeText(this, I18n.t("远控已写入剪贴板"), android.widget.Toast.LENGTH_SHORT).show();
                result.complete(null);
            } catch (Exception e) { result.completeExceptionally(e); }
        };
        main.post(action);
        try { result.get(4, TimeUnit.SECONDS); }
        catch (ExecutionException e) {
            if (e.getCause() instanceof ToolsHttp.Failure) throw (ToolsHttp.Failure) e.getCause();
            throw e;
        }
        catch (TimeoutException e) { throw new ToolsHttp.Failure(408, "手机剪贴板操作超时，未自动重发"); }
        finally {
            result.cancel(false);
            main.removeCallbacks(action);
        }
    }
    @Override public JSONObject displays()throws Exception{return new JSONObject().put("platform","android").put("imeEnter",Build.VERSION.SDK_INT>=30).put("items",new JSONArray().put(new JSONObject().put("id",0).put("name","手机")));}
    @Override public void input(JSONObject data, BooleanSupplier authorized) throws Exception {
        final int w, h, iw, ih, r;
        synchronized (frames) {
            w = screenWidth;
            h = screenHeight;
            iw = imageWidth;
            ih = imageHeight;
            r = rotation;
        }
        if (data.optInt("frameWidth") != iw || data.optInt("frameHeight") != ih) {
            throw new ToolsHttp.Failure(409, "画面尺寸已变化，请等待刷新");
        }
        RemoteInputService.execute(data, w, h, () -> {
            synchronized (frames) {
                return !isStopped() && imageWidth == iw && imageHeight == ih && rotation == r
                        && authorized.getAsBoolean() && !getSystemService(KeyguardManager.class).isKeyguardLocked();
            }
        });
    }
    @Override public int confirm(String address) throws Exception {
        CompletableFuture<Integer> decision = new CompletableFuture<>();
        synchronized (confirmation) {
            if (isStopped()) return 0;
            approval = decision;
            pendingAddress = address;
        }
        main.post(this::updateNotification);
        try {
            int result = decision.get(30, TimeUnit.SECONDS);
            return isStopped() ? 0 : result;
        } catch (TimeoutException e) { return 0; }
        finally {
            synchronized (confirmation) {
                if (approval == decision) {
                    approval = null;
                    pendingAddress = "";
                }
            }
            main.post(this::updateNotification);
        }
    }
    @Override public void disconnected(){main.post(this::updateNotification);}
    private Notification notification(){
        PendingIntent open=PendingIntent.getActivity(this,41,new Intent(this,PhoneRemoteActivity.class),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop=PendingIntent.getService(this,42,new Intent(this,PhoneRemoteService.class).setAction("stop"),PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        String waiting=pendingAddress(),connected=connectedAddress();
        return new Notification.Builder(this,"phone-remote").setSmallIcon(R.drawable.ic_notify).setContentTitle(waiting.isEmpty()?connected.isEmpty()?"手机远控已开启":"手机正在被远程控制":"远控请求待确认").setContentText(waiting.isEmpty()?connected:waiting).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setVisibility(Notification.VISIBILITY_PRIVATE).addAction(new Notification.Action.Builder(null,"停止远控",stop).build()).build();
    }
    private void updateNotification() { if (!isStopped()) getSystemService(NotificationManager.class).notify(41, notification()); }
    private void releaseCapture() {
        main.removeCallbacks(heartbeat);
        if (access != null) {
            access.close();
            access = null;
        }
        ImageReader old;
        synchronized (frames) {
            old = reader;
            reader = null;
            encoder.reset();
            frames.notifyAll();
        }
        if (display != null) {
            display.release();
            display = null;
        }
        if (old != null) old.close();
        MediaProjection previous = projection;
        projection = null;
        if (previous != null) {
            if (projectionCallback != null) previous.unregisterCallback(projectionCallback);
            projectionCallback = null;
            previous.stop();
        }
    }
    @Override public synchronized void onDestroy() {
        lifecycle = Lifecycle.DESTROYED;
        if (instance == this) instance = null;
        answer(false);
        releaseCapture();
        main.removeCallbacksAndMessages(null);
        encoder.close();
        if(captureThread!=null){captureHandler.post(()->{if(rawBitmap!=null)rawBitmap.recycle();if(croppedBitmap!=null)croppedBitmap.recycle();rawBitmap=croppedBitmap=null;paddedBuffer=null;});captureThread.quitSafely();}
        if(receiverRegistered)unregisterReceiver(locked);stopForeground(STOP_FOREGROUND_REMOVE);super.onDestroy();
    }
}
