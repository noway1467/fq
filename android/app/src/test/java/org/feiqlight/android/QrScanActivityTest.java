package org.feiqlight.android;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.ComponentName;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Looper;
import android.util.Size;
import android.view.View;
import android.view.ViewGroup;
import android.view.Surface;
import android.view.TextureView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.robolectric.Shadows.shadowOf;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class) @Config(sdk=35) @GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class QrScanActivityTest {
    private static final class PreviewTexture extends android.graphics.SurfaceTexture {
        int width, height;
        PreviewTexture() { super(0); }
        @Override public void setDefaultBufferSize(int width, int height) {
            super.setDefaultBufferSize(width, height);
            this.width = width;
            this.height = height;
        }
    }
    private static final String CODE="feiq://pair/v1?id="+"a".repeat(32)+"&fp="+"b".repeat(64)+"&ep=192.168.1.2:2425";
    private static Object field(Object target,String name)throws Exception { Field f=target.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(target); }
    private static void set(Object target,String name,Object value)throws Exception { Field f=target.getClass().getDeclaredField(name); f.setAccessible(true); f.set(target,value); }
    private static void accept(QrScanActivity activity,String text)throws Exception { Method method=QrScanActivity.class.getDeclaredMethod("acceptText",String.class); method.setAccessible(true); method.invoke(activity,text); }
    private static <T extends View>T find(View view,Class<T> type) {
        if(type.isInstance(view)) return type.cast(view);
        if(view instanceof ViewGroup) for(int i=0;i<((ViewGroup)view).getChildCount();i++) { T found=find(((ViewGroup)view).getChildAt(i),type); if(found!=null)return found; }
        return null;
    }
    @Test public void cameraPermissionIsRequestedOnlyWhenScanPageResumesAndDenialKeepsFallbacks()throws Exception {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.CAMERA);
        ActivityController<QrScanActivity> controller=Robolectric.buildActivity(QrScanActivity.class).create().start();
        QrScanActivity activity=controller.get();
        try {
            assertNull(shadowOf(activity).getLastRequestedPermission());
            controller.resume(); assertArrayEquals(new String[]{Manifest.permission.CAMERA},shadowOf(activity).getLastRequestedPermission().requestedPermissions);
            activity.onRequestPermissionsResult(71,new String[]{Manifest.permission.CAMERA},new int[]{-1});
            assertEquals(View.VISIBLE,((Button)field(activity,"pick")).getVisibility()); assertTrue(((Button)field(activity,"paste")).isEnabled());
            ((Button)field(activity,"pick")).performClick();
            Intent intent=shadowOf(activity).getNextStartedActivityForResult().intent;
            assertEquals(Intent.ACTION_OPEN_DOCUMENT,intent.getAction()); assertEquals("image/*",intent.getType());
            int generation=(Integer)field(activity,"cameraGeneration"); controller.pause();
            assertTrue((Integer)field(activity,"cameraGeneration")>generation);
            assertNull(field(activity,"camera")); assertNull(field(activity,"reader")); assertNull(field(activity,"cameraThread"));
        } finally { controller.stop().destroy(); }
    }
    @Test @Config(shadows = Recheck128Test.SettingsActivityShadow.class)
    public void unavailablePermissionSettingsKeepsImageAndPasteFallbacks() throws Exception {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.CAMERA);
        android.os.Bundle state = new android.os.Bundle();
        state.putBoolean("camera_requested", true);
        try (var controller = Robolectric.buildActivity(QrScanActivity.class).create(state).start().resume()) {
            QrScanActivity activity = controller.get();
            Button retry = (Button) field(activity, "retry");
            assertEquals("打开相机权限设置", retry.getText().toString());
            Recheck128Test.SettingsActivityShadow.allowedAction = null;
            Recheck128Test.SettingsActivityShadow.securityFailure = true;
            retry.performClick();
            assertTrue(((TextView) field(activity, "status")).getText().toString().contains("无法打开相机权限设置"));
            Recheck128Test.SettingsActivityShadow.securityFailure = false;
            retry.performClick();
            assertFalse(activity.isFinishing());
            assertTrue(((Button) field(activity, "pick")).isEnabled());
            assertTrue(((Button) field(activity, "paste")).isEnabled());
        } finally {
            Recheck128Test.SettingsActivityShadow.securityFailure = false;
            Recheck128Test.SettingsActivityShadow.attempted.clear();
        }
    }
    @Test public void pastingIsExplicitAndReturnsTextWithoutOpeningUrlOrStartingService()throws Exception {
        ActivityController<QrScanActivity> controller=Robolectric.buildActivity(QrScanActivity.class).create().start().resume();
        QrScanActivity activity=controller.get();
        try {
            Intent permission=shadowOf(activity).getNextStartedActivity();
            assertEquals("android.content.pm.action.REQUEST_PERMISSIONS",permission.getAction());
            activity.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("synthetic",CODE));
            ((Button)field(activity,"paste")).performClick();
            android.app.AlertDialog dialog=ShadowAlertDialog.getLatestAlertDialog();
            EditText input=find(dialog.getWindow().getDecorView(),EditText.class); assertEquals(CODE,input.getText().toString());
            input.setText("https://example.invalid/"); dialog.getButton(-1).performClick(); assertFalse(activity.isFinishing()); assertNotNull(input.getError());
            input.setText(CODE); dialog.getButton(-1).performClick(); assertTrue(activity.isFinishing());
            assertEquals(Activity.RESULT_OK,shadowOf(activity).getResultCode());
            assertEquals(CODE,shadowOf(activity).getResultIntent().getStringExtra(QrScanActivity.EXTRA_TEXT));
            assertNull(shadowOf(activity).getNextStartedActivity());
        } finally { controller.pause().stop().destroy(); }
    }
    @Test public void backgroundAndInvalidResultsCannotFinishPageAndOnlyOneValidResultIsAccepted()throws Exception {
        ActivityController<QrScanActivity> controller=Robolectric.buildActivity(QrScanActivity.class).create().start().resume();
        QrScanActivity activity=controller.get();
        try {
            accept(activity,"https://example.invalid/"); assertFalse(activity.isFinishing());
            controller.pause(); accept(activity,CODE); assertFalse(activity.isFinishing());
            controller.resume(); accept(activity,CODE); assertTrue(activity.isFinishing());
            accept(activity,CODE+"x"); assertEquals(CODE,shadowOf(activity).getResultIntent().getStringExtra(QrScanActivity.EXTRA_TEXT));
        } finally { controller.pause().stop().destroy(); }
    }
    @Test public void pickerResultIsDeferredWhileBackgroundedAndDestroyedPageRejectsLateWork()throws Exception {
        ActivityController<QrScanActivity> controller=Robolectric.buildActivity(QrScanActivity.class).create().start().resume();
        QrScanActivity activity=controller.get(); controller.pause(); set(activity,"pendingText",CODE);
        assertFalse(activity.isFinishing()); controller.resume(); assertTrue(activity.isFinishing());
        int generation=(Integer)field(activity,"imageGeneration"); controller.pause().stop().destroy();
        assertTrue((Integer)field(activity,"imageGeneration")>generation);
        assertTrue(((java.util.concurrent.ExecutorService)field(activity,"images")).isShutdown());
    }
    @Test public void sampledFileImageRoundTripsAndBrokenImageReportsFailure()throws Exception {
        File root=new File(System.getProperty("java.io.tmpdir"),"qr-images"); assertTrue(root.isDirectory()||root.mkdirs());
        File file=new File(root,"qr.png"); Bitmap image=QrImages.create(CODE,640);
        try(FileOutputStream output=new FileOutputStream(file)) { assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,output)); } finally {image.recycle();}
        assertEquals(CODE,QrImages.decode(RuntimeEnvironment.getApplication(),Uri.fromFile(file)));
        File bad=new File(root,"bad.png"); java.nio.file.Files.write(bad.toPath(),"not an image".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThrows(java.io.IOException.class,()->QrImages.decode(RuntimeEnvironment.getApplication(),Uri.fromFile(bad)));
    }
    @Test public void previewSizeUsesCommonBoundedRearCameraFormat() {
        Size a=new Size(640,480),b=new Size(1280,720),large=new Size(4000,3000);
        assertEquals(b,QrScanActivity.chooseSize(new Size[]{a,b,large},new Size[]{b,large}));
        assertNull(QrScanActivity.chooseSize(new Size[]{large},new Size[]{large}));
        assertNull(QrScanActivity.chooseSize(null,new Size[]{a}));
    }
    @Test public void scanPageRequestsPortraitButPreviewFitsEveryDisplayRotation()throws Exception {
        ActivityController<QrScanActivity> controller=Robolectric.buildActivity(QrScanActivity.class)
                .create().start().resume().visible();
        try {
            QrScanActivity activity=controller.get();
            TextureView preview=(TextureView)field(activity,"preview");
            PreviewTexture texture = new PreviewTexture();
            preview.setSurfaceTexture(texture);
            set(activity,"captureSize",new Size(1280,720));
            int[][] directions={{1,0},{0,-1},{-1,0},{0,1}};
            for (int sensor : new int[]{90,270,0,180}) {
                for (int rotation = 0; rotation < 4; rotation++) {
                    set(activity,"sensorOrientation",sensor);
                    shadowOf(activity.getWindowManager().getDefaultDisplay()).setRotation(rotation);
                    int width=rotation%2==0?360:600;
                    int height=rotation%2==0?600:360;
                    preview.layout(0,0,width,height);
                    // 模拟 TextureView.onSizeChanged 覆盖缓冲尺寸后再通知应用的真实顺序。
                    texture.setDefaultBufferSize(width, height);
                    preview.getSurfaceTextureListener().onSurfaceTextureSizeChanged(texture, width, height);
                    assertEquals("布局变化不能改掉相机采集宽度", 1280, texture.width);
                    assertEquals("布局变化不能改掉相机采集高度", 720, texture.height);
                    Matrix matrix=preview.getTransform(new Matrix());
                    float[] center={width/2f,height/2f};
                    matrix.mapPoints(center);
                    assertEquals(width/2f,center[0],0.01f);
                    assertEquals(height/2f,center[1],0.01f);
                    float naturalWidth=sensor%180==0?1280:720;
                    float naturalHeight=sensor%180==0?720:1280;
                    float[] pixels={width/naturalWidth,0,0,height/naturalHeight};
                    matrix.mapVectors(pixels);
                    float scale=(float)Math.hypot(pixels[0],pixels[1]);
                    assertEquals("等比缩放",scale,Math.hypot(pixels[2],pixels[3]),0.001);
                    String label="sensor="+sensor+", display="+rotation;
                    assertEquals(label,directions[rotation][0]*scale,pixels[0],0.001f);
                    assertEquals(label,directions[rotation][1]*scale,pixels[1],0.001f);
                    assertEquals(label,-directions[rotation][1]*scale,pixels[2],0.001f);
                    assertEquals(label,directions[rotation][0]*scale,pixels[3],0.001f);
                    RectF bounds=new RectF(0,0,width,height);
                    matrix.mapRect(bounds);
                    assertTrue(label,bounds.left<=0.01f && bounds.top<=0.01f
                            && bounds.right>=width-0.01f && bounds.bottom>=height-0.01f);
                    assertTrue("居中裁切只溢出一个方向",Math.abs(bounds.width()-width)<0.01f
                            || Math.abs(bounds.height()-height)<0.01f);
                }
            }
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,activity.getPackageManager()
                    .getActivityInfo(new ComponentName(activity,QrScanActivity.class),0).screenOrientation);
        } finally { controller.pause().stop().destroy(); }
    }
    @Test public void cameraDeviceAndReaderCloseOnPauseAndLateOpenCannotReviveThem()throws Exception {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA);
        android.hardware.camera2.CameraManager manager=RuntimeEnvironment.getApplication().getSystemService(android.hardware.camera2.CameraManager.class);
        android.hardware.camera2.CameraCharacteristics characteristics=org.robolectric.shadows.ShadowCameraCharacteristics.newCameraCharacteristics();
        shadowOf(characteristics).set(android.hardware.camera2.CameraCharacteristics.LENS_FACING,android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK);
        shadowOf(characteristics).set(android.hardware.camera2.CameraCharacteristics.SENSOR_ORIENTATION,90);
        shadowOf(characteristics).set(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP,
                org.robolectric.shadows.StreamConfigurationMapBuilder.newBuilder().addOutputSize(android.graphics.ImageFormat.YUV_420_888,new Size(640,480)).addOutputSize(new Size(640,480)).build());
        shadowOf(manager).addCamera("0",characteristics);
        ActivityController<QrScanActivity> controller=Robolectric.buildActivity(QrScanActivity.class).create().start().resume().visible();
        QrScanActivity activity=controller.get();
        try {
            android.view.TextureView preview=(android.view.TextureView)field(activity,"preview");
            if(!preview.isAvailable()) preview.setSurfaceTexture(new android.graphics.SurfaceTexture(0));
            preview.getSurfaceTextureListener().onSurfaceTextureAvailable(preview.getSurfaceTexture(),360,400);
            shadowOf(Looper.getMainLooper()).idle();
            android.hardware.camera2.CameraDevice opened=(android.hardware.camera2.CameraDevice)field(activity,"camera");
            assertNotNull(opened); assertNotNull(field(activity,"reader"));
            controller.pause(); shadowOf(Looper.getMainLooper()).idle();
            assertNull(field(activity,"camera")); assertNull(field(activity,"reader")); assertNull(field(activity,"cameraThread"));
            assertThrows(IllegalStateException.class,()->opened.createCaptureRequest(android.hardware.camera2.CameraDevice.TEMPLATE_PREVIEW));
            controller.resume(); controller.pause(); shadowOf(Looper.getMainLooper()).idle();
            assertNull(field(activity,"camera")); assertNull(field(activity,"reader"));
        } finally { controller.stop().destroy(); }
    }
    @Test public void halfTurnRefreshesPreviewWithoutResizeAndLateDisplayCallbackStopsOnPause()throws Exception {
        ActivityController<QrScanActivity> controller=Robolectric.buildActivity(QrScanActivity.class)
                .create().start().resume().visible();
        try {
            QrScanActivity activity=controller.get();
            TextureView preview=(TextureView)field(activity,"preview");
            preview.layout(0,0,360,600);
            set(activity,"captureSize",new Size(1280,720));
            set(activity,"sensorOrientation",90);
            DisplayManager.DisplayListener listener=(DisplayManager.DisplayListener)field(activity,"displayListener");
            android.view.Display display=activity.getWindowManager().getDefaultDisplay();
            shadowOf(display).setRotation(Surface.ROTATION_0);
            listener.onDisplayChanged(display.getDisplayId());
            float[] upright=new float[9],flipped=new float[9],paused=new float[9];
            preview.getTransform(new Matrix()).getValues(upright);
            shadowOf(display).setRotation(Surface.ROTATION_180);
            listener.onDisplayChanged(display.getDisplayId());
            preview.getTransform(new Matrix()).getValues(flipped);
            assertEquals(-upright[Matrix.MSCALE_X],flipped[Matrix.MSCALE_X],0.001f);
            assertEquals(-upright[Matrix.MSCALE_Y],flipped[Matrix.MSCALE_Y],0.001f);
            controller.pause();
            shadowOf(display).setRotation(Surface.ROTATION_0);
            listener.onDisplayChanged(display.getDisplayId());
            preview.getTransform(new Matrix()).getValues(paused);
            assertArrayEquals(flipped,paused,0.001f);
            controller.resume();
            listener.onDisplayChanged(display.getDisplayId());
            preview.getTransform(new Matrix()).getValues(paused);
            assertArrayEquals(upright,paused,0.001f);
        } finally { controller.pause().stop().destroy(); }
    }
    @Test public void nonFeiqImageKeepsRetryAvailable()throws Exception {
        ActivityController<QrScanActivity> controller=Robolectric.buildActivity(QrScanActivity.class).create().start().resume();
        try {
            QrScanActivity activity=controller.get(); controller.pause();
            ((Button)field(activity,"retry")).setVisibility(View.GONE); set(activity,"pendingText","https://example.invalid");
            controller.resume(); assertFalse(activity.isFinishing()); assertEquals(View.VISIBLE,((Button)field(activity,"retry")).getVisibility());
        } finally { controller.pause().stop().destroy(); }
    }
    @Test @Config(qualifiers="w360dp-h640dp-mdpi") public void lightDarkAndLandscapeLayoutsKeepFallbackActionsVisible()throws Exception {
        Context context=RuntimeEnvironment.getApplication();
        for(boolean dark:new boolean[]{false,true}) for(boolean landscape:new boolean[]{false,true}) {
            RuntimeEnvironment.setQualifiers(landscape?"w800dp-h400dp-land-mdpi":"w360dp-h640dp-port-mdpi");
            context.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",dark).putBoolean("follow_system_theme",false).commit();
            ActivityController<QrScanActivity> controller=Robolectric.buildActivity(QrScanActivity.class).create().start().resume().visible();
            try {
                QrScanActivity activity=controller.get(); activity.onRequestPermissionsResult(71,new String[]{Manifest.permission.CAMERA},new int[]{-1});
                View view=activity.getWindow().getDecorView();
                int width=landscape?800:360,height=landscape?400:640;
                view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY)); view.layout(0,0,width,height);
                Bitmap render=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
                view.draw(new Canvas(render));
                File output=new File(System.getProperty("feiq.previewDir"));
                assertTrue(output.isDirectory()||output.mkdirs());
                String fileName="qr-scan-"+(dark?"dark":"light")+"-"+(landscape?"landscape":"portrait")+".png";
                try(FileOutputStream stream=new FileOutputStream(new File(output,fileName))) {
                    assertTrue(render.compress(Bitmap.CompressFormat.PNG,100,stream));
                } finally { render.recycle(); }
                TextureView preview=(TextureView)field(activity,"preview");
                assertTrue("横向窗口必须保留足够取景高度",!landscape || preview.getHeight()>=height*0.7f);
                if(landscape) {
                    int[] cameraPosition=new int[2],buttonPosition=new int[2];
                    preview.getLocationInWindow(cameraPosition);
                    ((Button)field(activity,"pick")).getLocationInWindow(buttonPosition);
                    assertTrue("横向操作区应位于取景框右侧",buttonPosition[0]>=cameraPosition[0]+preview.getWidth());
                }
                for(String name:new String[]{"retry","pick","paste"}) {
                    Button button=(Button)field(activity,name);
                    assertTrue(button.getWidth()>0);
                    assertTrue(button.getHeight()>=48);
                    android.graphics.Rect rect=new android.graphics.Rect();
                    int[] position=new int[2];
                    button.getLocationInWindow(position);
                    String label=fileName+" "+name+" at "+java.util.Arrays.toString(position)
                            +" size="+button.getWidth()+"x"+button.getHeight();
                    assertTrue(label,button.getGlobalVisibleRect(rect));
                    assertEquals(label+" visible="+rect,button.getHeight(),rect.height());
                }
                TextView status=(TextView)field(activity,"status");
                ScrollView scroll=(ScrollView)status.getParent().getParent();
                for(String text:new String[]{"Camera permission is unavailable. Please choose a QR image. ".repeat(8),""}) {
                    status.setText(text);
                    view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));
                    view.layout(0,0,width,height);
                    scroll.scrollTo(0,scroll.getChildAt(0).getHeight());
                    android.graphics.Rect visible=new android.graphics.Rect();
                    Button paste=(Button)field(activity,"paste");
                    assertTrue(paste.getGlobalVisibleRect(visible));
                    assertEquals(paste.getHeight(),visible.height());
                    assertTrue(!landscape || preview.getHeight()>=height*0.7f);
                }
                int resizedWidth=landscape?360:640,resizedHeight=landscape?640:320;
                view.measure(View.MeasureSpec.makeMeasureSpec(resizedWidth,View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(resizedHeight,View.MeasureSpec.EXACTLY));
                view.layout(0,0,resizedWidth,resizedHeight);
                View body=(View)preview.getParent().getParent();
                if(resizedWidth>resizedHeight) {
                    assertEquals("横向取景框占满内容高度",body.getHeight(),preview.getHeight());
                } else {
                    assertEquals("竖向操作区以外的高度均用于取景",
                            body.getHeight()-scroll.getHeight(),preview.getHeight());
                    assertTrue("竖向保留可用取景区域",preview.getHeight()>=240);
                }
            } finally {controller.pause().stop().destroy();}
        }
        context.getSharedPreferences("settings",0).edit().clear().commit(); shadowOf(Looper.getMainLooper()).idle();
    }
}
