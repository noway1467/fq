package org.feiqlight.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.feiqlight.android.core.QrDecoder;

public final class QrScanActivity extends Activity {
    public static final String EXTRA_TEXT = "qr_text";
    private static final int CAMERA_PERMISSION = 71, PICK_IMAGE = 72;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService images = Executors.newSingleThreadExecutor();
    private final Object imageLock = new Object();
    private TextureView preview;
    private TextView status, viewfinderHint;
    private Button retry, pick, paste;
    private boolean resumed, requestedPermission, opening, finished, importing, dark;
    private volatile int cameraGeneration;
    private int imageGeneration, blue, surface, ink, muted, pale, sensorOrientation;
    private long lastFrame;
    private String pendingText, pendingError;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private HandlerThread cameraThread;
    private Surface previewSurface;
    private Size captureSize;
    private AlertDialog pasteDialog;
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        public void onDisplayAdded(int displayId) {}
        public void onDisplayRemoved(int displayId) {}
        public void onDisplayChanged(int displayId) {
            if (resumed && displayId == getWindowManager().getDefaultDisplay().getDisplayId()) {
                transformPreview();
            }
        }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        I18n.load(this);
        dark = SystemBars.isDark(this);
        int[] palette = MainActivity.themePalette(this,dark);
        blue=palette[0]; surface=palette[1]; ink=palette[2]; muted=palette[3]; pale=palette[4];
        requestedPermission = saved != null && saved.getBoolean("camera_requested");
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL); root.setBackgroundColor(surface);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL); top.setPadding(dp(8),dp(4),dp(16),dp(4));
        Button back = action("←",false); back.setTextSize(20); back.setContentDescription(I18n.t("返回")); back.setOnClickListener(v->finish());
        top.addView(back,new LinearLayout.LayoutParams(dp(48),dp(48)));
        TextView title = new TextView(this);
        title.setText(I18n.t("扫一扫添加设备")); title.setTextSize(19); title.setTextColor(ink); title.setTypeface(null,Typeface.BOLD);
        top.addView(title,new LinearLayout.LayoutParams(0,-2,1)); root.addView(top);

        FrameLayout viewfinder = new FrameLayout(this); viewfinder.setBackgroundColor(pale);
        preview = new TextureView(this); preview.setContentDescription(I18n.t("二维码取景画面"));
        viewfinder.addView(preview,new FrameLayout.LayoutParams(-1,-1));
        viewfinderHint = new TextView(this); viewfinderHint.setText(I18n.t("将飞Q连接二维码放入画面"));
        viewfinderHint.setTextSize(14); viewfinderHint.setTextColor(0xffffffff); viewfinderHint.setGravity(Gravity.CENTER);
        viewfinderHint.setPadding(dp(12),dp(8),dp(12),dp(8)); viewfinderHint.setBackgroundColor(0x99000000);
        FrameLayout.LayoutParams tip = new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);
        viewfinder.addView(viewfinderHint,tip);

        LinearLayout controls = new LinearLayout(this); controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(16),dp(12),dp(16),dp(12));
        status = new TextView(this); status.setTextSize(14); status.setTextColor(muted);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        controls.addView(status,new LinearLayout.LayoutParams(-1,-2));
        retry = action("开启相机",true);
        retry.setOnClickListener(v -> {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera();
            else if (requestedPermission && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                Intent details = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                if (!SettingsUi.openSystemSettings(this, details)) {
                    showCameraError("无法打开相机权限设置，请在系统设置中允许飞Q使用相机，也可选择二维码图片或粘贴连接串。");
                }
            } else requestCamera();
        });
        controls.addView(retry,buttonLayout());
        pick = action("选择二维码图片",false); pick.setOnClickListener(v->chooseImage()); controls.addView(pick,buttonLayout());
        paste = action("粘贴连接串",false); paste.setOnClickListener(v->showPaste()); controls.addView(paste,buttonLayout());
        ScrollView scroll = new ScrollView(this);
        scroll.addView(controls);
        // 按实际可用窗口测量，兼容大屏或分屏忽略竖屏请求后的窗口尺寸。
        LinearLayout body = new LinearLayout(this) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int width = View.MeasureSpec.getSize(widthSpec);
                boolean wide = width > View.MeasureSpec.getSize(heightSpec);
                setOrientation(wide ? HORIZONTAL : VERTICAL);
                LinearLayout.LayoutParams frame = (LinearLayout.LayoutParams)viewfinder.getLayoutParams();
                frame.width = wide ? 0 : LinearLayout.LayoutParams.MATCH_PARENT;
                frame.height = wide ? LinearLayout.LayoutParams.MATCH_PARENT : 0;
                LinearLayout.LayoutParams actions = (LinearLayout.LayoutParams)scroll.getLayoutParams();
                actions.width = wide ? Math.min(dp(280), width / 2) : LinearLayout.LayoutParams.MATCH_PARENT;
                actions.height = wide ? LinearLayout.LayoutParams.MATCH_PARENT : LinearLayout.LayoutParams.WRAP_CONTENT;
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(viewfinder,new LinearLayout.LayoutParams(-1,0,1));
        body.addView(scroll,new LinearLayout.LayoutParams(-1,-2));
        root.addView(body,new LinearLayout.LayoutParams(-1,0,1));
        setContentView(root); SystemBars.apply(getWindow(),surface,dark);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v,insets)->{
                android.graphics.Insets bars=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                v.setPadding(bars.left,bars.top,bars.right,bars.bottom); return insets;
            });
        } else root.setFitsSystemWindows(true);
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture texture,int width,int height) { startCamera(); }
            public void onSurfaceTextureSizeChanged(SurfaceTexture texture,int width,int height) { transformPreview(); }
            public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) { stopCamera(); return true; }
            public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
        });
    }

    private int dp(int value) { return Math.round(value*getResources().getDisplayMetrics().density); }
    private LinearLayout.LayoutParams buttonLayout() {
        LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(-1,-2); layout.topMargin=dp(8); return layout;
    }
    private Button action(String text,boolean primary) {
        Button button=new Button(this); button.setText(I18n.t(text)); button.setTextSize(14); button.setAllCaps(false);
        button.setMinHeight(dp(48)); button.setMinimumHeight(dp(48)); button.setStateListAnimator(null);
        button.setTextColor(primary?0xffffffff:ink); button.setPadding(dp(12),dp(8),dp(12),dp(8));
        GradientDrawable fill=new GradientDrawable(); fill.setColor(primary?blue:pale); fill.setCornerRadius(dp(12));
        button.setBackground(new android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x22888888),fill,null));
        return button;
    }

    private void requestCamera() {
        requestedPermission=true;
        requestPermissions(new String[]{Manifest.permission.CAMERA},CAMERA_PERMISSION);
    }
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] grants) {
        super.onRequestPermissionsResult(request,permissions,grants);
        if (request!=CAMERA_PERMISSION) return;
        if (grants.length>0 && grants[0]==PackageManager.PERMISSION_GRANTED) startCamera();
        else showCameraError("相机权限未开启，可选择二维码图片或粘贴连接串。");
    }
    private void showCameraError(String text) {
        status.setText(I18n.dynamic(text)); retry.setVisibility(View.VISIBLE);
        preview.setAlpha(0f); viewfinderHint.setText(I18n.t("相机未开启"));
        boolean denied=checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED;
        retry.setText(I18n.t(denied && requestedPermission && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) ? "打开相机权限设置" : "开启相机"));
    }

    @SuppressWarnings("deprecation")
    private void startCamera() {
        if (!resumed || finished || importing || pasteDialog!=null || camera!=null || opening) return;
        if (checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED) {
            showCameraError("相机权限未开启，可选择二维码图片或粘贴连接串。"); return;
        }
        if (!preview.isAvailable()) { status.setText(I18n.t("正在准备相机…")); return; }
        CameraManager manager=getSystemService(CameraManager.class);
        try {
            String chosen=null; CameraCharacteristics characteristics=null;
            for (String id:manager.getCameraIdList()) {
                CameraCharacteristics candidate=manager.getCameraCharacteristics(id);
                Integer facing=candidate.get(CameraCharacteristics.LENS_FACING);
                if (facing!=null && facing==CameraCharacteristics.LENS_FACING_BACK) { chosen=id; characteristics=candidate; break; }
            }
            if (chosen==null) { showCameraError("没有可用的后置相机，请选择二维码图片或粘贴连接串。"); return; }
            StreamConfigurationMap map=characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map==null) { showCameraError("相机不支持所需画面格式，请选择二维码图片。"); return; }
            captureSize=chooseSize(map.getOutputSizes(ImageFormat.YUV_420_888),map.getOutputSizes(SurfaceTexture.class));
            if (captureSize==null) { showCameraError("相机不支持所需画面格式，请选择二维码图片。"); return; }
            Integer orientation=characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation=orientation==null?0:orientation;
            int[] modes=characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            boolean continuous=false;
            if (modes!=null) for (int mode:modes) if (mode==CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) continuous=true;
            final boolean autofocus=continuous;
            int generation=++cameraGeneration; opening=true; lastFrame=0;
            cameraThread=new HandlerThread("feiq-qr-camera"); cameraThread.start();
            reader=ImageReader.newInstance(captureSize.getWidth(),captureSize.getHeight(),ImageFormat.YUV_420_888,2);
            reader.setOnImageAvailableListener(source->readFrame(source,generation),new Handler(cameraThread.getLooper()));
            SurfaceTexture texture=preview.getSurfaceTexture(); texture.setDefaultBufferSize(captureSize.getWidth(),captureSize.getHeight());
            previewSurface=new Surface(texture); transformPreview();
            preview.setAlpha(1f); viewfinderHint.setText(I18n.t("将飞Q连接二维码放入画面"));
            status.setText(I18n.t("正在打开相机…")); retry.setVisibility(View.GONE);
            manager.openCamera(chosen,new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice opened) {
                    if (!resumed || generation!=cameraGeneration) { opened.close(); return; }
                    camera=opened; opening=false;
                    try {
                        opened.createCaptureSession(Arrays.asList(previewSurface,reader.getSurface()),new CameraCaptureSession.StateCallback() {
                            public void onConfigured(CameraCaptureSession configured) {
                                if (!resumed || generation!=cameraGeneration) { configured.close(); return; }
                                session=configured;
                                try {
                                    CaptureRequest.Builder request=opened.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                    request.addTarget(previewSurface); request.addTarget(reader.getSurface());
                                    if (autofocus) request.set(CaptureRequest.CONTROL_AF_MODE,CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                                    configured.setRepeatingRequest(request.build(),null,main);
                                    status.setText(I18n.t("对准另一台设备的飞Q连接二维码。"));
                                } catch (CameraAccessException | IllegalStateException error) { cameraFailed(generation,"相机预览失败，请重试或选择二维码图片。"); }
                            }
                            public void onConfigureFailed(CameraCaptureSession failed) { failed.close(); cameraFailed(generation,"相机画面配置失败，请重试或选择二维码图片。"); }
                        },main);
                    } catch (CameraAccessException | IllegalStateException error) { cameraFailed(generation,"相机启动失败，请重试或选择二维码图片。"); }
                }
                public void onDisconnected(CameraDevice disconnected) { disconnected.close(); cameraFailed(generation,"相机已断开，请重试或选择二维码图片。"); }
                public void onError(CameraDevice failed,int error) { failed.close(); cameraFailed(generation,"相机暂时不可用，请关闭其他相机应用后重试。"); }
            },main);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException error) {
            stopCamera(); showCameraError("无法打开相机，请检查权限，或选择二维码图片。");
        }
    }

    static Size chooseSize(Size[] yuv,Size[] textures) {
        if (yuv==null || textures==null) return null;
        Size best=null;
        for (Size size:yuv) {
            if (size.getWidth()>1280 || size.getHeight()>960) continue;
            if (!Arrays.asList(textures).contains(size)) continue;
            if (best==null || (long)size.getWidth()*size.getHeight()>(long)best.getWidth()*best.getHeight()) best=size;
        }
        return best;
    }
    private void transformPreview() {
        if (captureSize == null || preview.getWidth() == 0 || preview.getHeight() == 0) return;
        // TextureView 改变尺寸时会把缓冲区改成控件尺寸；相机会话必须始终使用选定的采集比例。
        SurfaceTexture texture = preview.getSurfaceTexture();
        if (texture != null) texture.setDefaultBufferSize(captureSize.getWidth(), captureSize.getHeight());
        int rotation = getWindowManager().getDefaultDisplay().getRotation() * 90;
        float width = preview.getWidth(), height = preview.getHeight();
        // TextureView 已按传感器方向显示内容；先还原自然方向比例，再只补偿屏幕旋转。
        boolean sensorSwapsAxes = sensorOrientation % 180 != 0;
        float bufferWidth = sensorSwapsAxes ? captureSize.getHeight() : captureSize.getWidth();
        float bufferHeight = sensorSwapsAxes ? captureSize.getWidth() : captureSize.getHeight();
        boolean displaySwapsAxes = rotation % 180 != 0;
        float scale = Math.max(width / (displaySwapsAxes ? bufferHeight : bufferWidth),
                height / (displaySwapsAxes ? bufferWidth : bufferHeight));
        Matrix matrix = new Matrix();
        matrix.setRectToRect(new RectF(0,0,width,height),
                new RectF(-bufferWidth/2,-bufferHeight/2,bufferWidth/2,bufferHeight/2),Matrix.ScaleToFit.FILL);
        matrix.postRotate(-rotation);
        matrix.postScale(scale,scale);
        matrix.postTranslate(width/2,height/2);
        preview.setTransform(matrix);
    }
    private void cameraFailed(int generation,String message) {
        if (generation!=cameraGeneration) return;
        stopCamera(); if (resumed) showCameraError(message);
    }
    private void readFrame(ImageReader source,int generation) {
        byte[] gray; int width,height;
        synchronized (imageLock) {
            if (generation!=cameraGeneration) return;
            try (Image image=source.acquireLatestImage()) {
                if (image==null) return;
                long now=SystemClock.elapsedRealtime();
                if (now-lastFrame<200) return;
                lastFrame=now; width=image.getWidth(); height=image.getHeight();
                Image.Plane plane=image.getPlanes()[0];
                gray=QrDecoder.copyLuminance(plane.getBuffer(),width,height,plane.getRowStride(),plane.getPixelStride());
            } catch (IllegalStateException | IllegalArgumentException error) {
                main.post(()->cameraFailed(generation,"无法读取相机画面，请重试或选择二维码图片。")); return;
            }
        }
        String text=QrDecoder.decode(gray,width,height);
        if (text!=null) main.post(()->{
            if (resumed && generation==cameraGeneration) acceptText(text);
        });
    }
    private void stopCamera() {
        ++cameraGeneration; opening=false;
        if (session!=null) { session.close(); session=null; }
        if (camera!=null) { camera.close(); camera=null; }
        synchronized (imageLock) {
            if (reader!=null) { reader.close(); reader=null; }
        }
        if (previewSurface!=null) { previewSurface.release(); previewSurface=null; }
        if (cameraThread!=null) { cameraThread.quitSafely(); cameraThread=null; }
    }

    private void chooseImage() {
        stopCamera();
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        DocumentPicker.open(this, pick, PICK_IMAGE, error -> showCameraError(error + "，也可粘贴连接串。"));
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if (request!=PICK_IMAGE || result!=RESULT_OK || data==null || data.getData()==null) return;
        int generation=++imageGeneration; Uri uri=data.getData(); importing=true;
        stopCamera(); status.setText(I18n.t("正在识别图片…")); pick.setEnabled(false); paste.setEnabled(false); retry.setVisibility(View.GONE);
        images.execute(()->{
            String value=null,message=null;
            try { value=QrImages.decode(this,uri); if (value==null) message="图片中未找到二维码，请选择清晰的完整二维码图片。"; }
            catch (IOException | SecurityException | IllegalArgumentException error) { message="无法读取二维码图片，请重新选择可访问的图片。"; }
            final String text=value, failure=message;
            main.post(()->{
                if (isDestroyed() || isFinishing() || generation!=imageGeneration) return;
                importing=false; pick.setEnabled(true); paste.setEnabled(true);
                pendingText=text; pendingError=failure; if (resumed) deliverImage();
            });
        });
    }
    private void deliverImage() {
        String text=pendingText,message=pendingError; pendingText=null; pendingError=null;
        if (message!=null) showCameraError(message);
        else if (text!=null) {
            if (isConnectionText(text)) acceptText(text);
            else showCameraError("图片中不是飞Q连接二维码，请重新选择或开启相机。");
        }
    }
    private void showPaste() {
        stopCamera();
        EditText input=new EditText(this); input.setTextColor(ink); input.setTextSize(14);
        input.setHint("feiq://pair/v1?…"); input.setHintTextColor(muted); input.setMaxLines(5);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(4096)});
        input.setPadding(dp(20),dp(12),dp(20),dp(12));
        // 只有用户点击粘贴时才读取剪贴板，不自动访问图片、URI 或其他应用。
        ClipData clip=getSystemService(ClipboardManager.class).getPrimaryClip();
        if (clip!=null && clip.getItemCount()>0 && clip.getItemAt(0).getText()!=null) input.setText(clip.getItemAt(0).getText());
        pasteDialog=new AlertDialog.Builder(this,dark?android.R.style.Theme_Material_Dialog_Alert:android.R.style.Theme_Material_Light_Dialog_Alert)
                .setTitle(I18n.t("粘贴飞Q连接串")).setView(input).setNegativeButton(I18n.t("取消"),null).setPositiveButton(I18n.t("使用连接串"),null).create();
        pasteDialog.setOnDismissListener(dialog->{pasteDialog=null; if (resumed && !finished) startCamera();});
        pasteDialog.show(); SystemBars.applyOverlay(pasteDialog.getWindow(),dark);
        pasteDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            if (isConnectionText(input.getText().toString())) { acceptText(input.getText().toString()); pasteDialog.dismiss(); }
            else input.setError(I18n.t("请粘贴完整的飞Q连接串。"));
        });
    }
    static boolean isConnectionText(String text) {
        if (text==null) return false;
        String value=text.trim();
        return value.startsWith("feiq://pair/v1?") && value.length()<=1024 && value.length()>15 && value.chars().allMatch(c->c>=33 && c<=126);
    }
    private void acceptText(String text) {
        if (!resumed || finished) return;
        if (!isConnectionText(text)) { status.setText(I18n.t("这不是飞Q连接二维码，请重新扫描。")); return; }
        finished=true; stopCamera();
        setResult(RESULT_OK,new Intent().putExtra(EXTRA_TEXT,text.trim())); finish();
    }
    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        // 180° 翻转不一定改变窗口大小，仍需刷新预览矩阵。
        getSystemService(DisplayManager.class).registerDisplayListener(displayListener,main);
        if (SystemBars.isDark(this)!=dark) { recreate(); return; }
        if (pendingText!=null || pendingError!=null) { deliverImage(); return; }
        if (!requestedPermission && checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED) requestCamera();
        else startCamera();
    }
    @Override protected void onPause() {
        resumed = false;
        getSystemService(DisplayManager.class).unregisterDisplayListener(displayListener);
        stopCamera();
        super.onPause();
    }
    @Override protected void onSaveInstanceState(Bundle out) { out.putBoolean("camera_requested",requestedPermission); super.onSaveInstanceState(out); }
    @Override protected void onDestroy() {
        ++imageGeneration; stopCamera(); images.shutdownNow(); main.removeCallbacksAndMessages(null);
        if (pasteDialog!=null) pasteDialog.dismiss(); super.onDestroy();
    }
}
