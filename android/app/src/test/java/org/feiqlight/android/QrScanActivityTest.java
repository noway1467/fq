package org.feiqlight.android;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Looper;
import android.util.Size;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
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
            context.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",dark).putBoolean("follow_system_theme",false).commit();
            ActivityController<QrScanActivity> controller=Robolectric.buildActivity(QrScanActivity.class).create().start().resume().visible();
            try {
                QrScanActivity activity=controller.get(); activity.onRequestPermissionsResult(71,new String[]{Manifest.permission.CAMERA},new int[]{-1});
                View view=activity.findViewById(android.R.id.content); int width=landscape?800:360,height=landscape?400:640;
                view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY)); view.layout(0,0,width,height);
                for(String name:new String[]{"retry","pick","paste"}) {
                    Button button=(Button)field(activity,name); assertTrue(button.getWidth()>0); assertTrue(button.getHeight()>=48);
                    android.graphics.Rect rect=new android.graphics.Rect(); assertTrue(button.getGlobalVisibleRect(rect)); assertEquals(button.getHeight(),rect.height());
                }
                Bitmap render=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888); view.draw(new Canvas(render));
                File output=new File(System.getProperty("feiq.previewDir")); assertTrue(output.isDirectory()||output.mkdirs());
                try(FileOutputStream stream=new FileOutputStream(new File(output,"qr-scan-"+(dark?"dark":"light")+"-"+(landscape?"landscape":"portrait")+".png"))) { assertTrue(render.compress(Bitmap.CompressFormat.PNG,100,stream)); } finally {render.recycle();}
            } finally {controller.pause().stop().destroy();}
        }
        context.getSharedPreferences("settings",0).edit().clear().commit(); shadowOf(Looper.getMainLooper()).idle();
    }
}
