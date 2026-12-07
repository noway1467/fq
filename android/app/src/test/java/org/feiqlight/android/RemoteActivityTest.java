package org.feiqlight.android;

import android.content.*;
import android.content.pm.ActivityInfo;
import android.net.Uri;
import android.view.*;
import android.webkit.WebView;
import android.webkit.WebResourceRequest;
import android.widget.Button;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.ActivityController;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w800dp-h360dp-land")
public final class RemoteActivityTest {
    @Test public void missingBrowserDoesNotLaunchRemoteWebView() {
        org.robolectric.android.controller.ServiceController<ChatService> service=Robolectric.buildService(ChatService.class).create();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service.get(),ChatService.class),service.get().onBind(new Intent()));
        try(ActivityController<MainActivity> controller=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity=controller.get();shadowOf(activity.getApplication()).checkActivities(true);
            Intent intent=ChatService.toolIntent(activity,Uri.parse("http://127.0.0.1:2426/#share"),"peer","share",false);
            activity.launchTool(intent);
            assertNull(shadowOf(activity).getNextStartedActivity());
            assertEquals("设备没有可用的浏览器，无法打开共享文件夹",org.robolectric.shadows.ShadowToast.getTextOfLatestToast());
        } finally {service.destroy();}
    }
    @Test public void onlyAcceptsExplicitIpv4RemoteTargets(){
        assertFalse(RemoteActivity.validTarget(Uri.parse("http://192.168.1.5:2426/#remote")));
        assertTrue(RemoteActivity.validTarget(Uri.parse("http://127.0.0.1:2426/#remote")));
        for(String value:new String[]{"file:///data/secret","http://example.org:2426/#remote","http://127.0.0.1:80/#remote","http://user@127.0.0.1:2426/#remote","http://127.0.0.1:2426/file#remote","http://999.0.0.1:2426/#remote","http://127.0.0.1:2426/?next=bad#remote"})assertFalse(value,RemoteActivity.validTarget(Uri.parse(value)));
    }
    @Test public void defaultsLandscapeRotatesWithoutReplacingWebViewAndRestrictsCapabilities(){
        Intent intent=new Intent(RuntimeEnvironment.getApplication(),RemoteActivity.class).setData(Uri.parse("http://127.0.0.1:2426/#remote"));
        try(ActivityController<RemoteActivity> controller=Robolectric.buildActivity(RemoteActivity.class,intent).setup()){
            RemoteActivity activity=controller.get();assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE,activity.getRequestedOrientation());
            WebView web=find(activity.getWindow().getDecorView(),WebView.class);assertNotNull(web);assertTrue(web.getSettings().getJavaScriptEnabled());assertFalse(web.getSettings().getAllowFileAccess());assertFalse(web.getSettings().getAllowContentAccess());assertFalse(web.getSettings().supportMultipleWindows());
            assertEquals("http://127.0.0.1:2426/#remote",shadowOf(web).getLastLoadedUrl());
            assertTrue(web.getSettings().getDomStorageEnabled());assertNull(find(activity.getWindow().getDecorView(),Button.class));
            assertTrue(web.getWebViewClient().shouldOverrideUrlLoading(web,request("http://evil.invalid:2426/native/rotate")));assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE,activity.getRequestedOrientation());
            assertTrue(web.getWebViewClient().shouldOverrideUrlLoading(web,request("http://127.0.0.1:2426/native/rotate")));assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,activity.getRequestedOrientation());assertSame(web,find(activity.getWindow().getDecorView(),WebView.class));
            assertFalse(activity.getSharedPreferences("settings",Context.MODE_PRIVATE).getBoolean("remote_landscape",true));
            controller.pause();assertTrue(shadowOf(web).getLastEvaluatedJavascript().contains("feiqPause"));controller.stop();
        }
    }
    @Test public void unavailablePageExitsInsteadOfLeavingWhiteWebView(){
        Intent intent=new Intent(RuntimeEnvironment.getApplication(),RemoteActivity.class).setData(Uri.parse("http://127.0.0.1:2426/#remote"));
        try(ActivityController<RemoteActivity> controller=Robolectric.buildActivity(RemoteActivity.class,intent).setup()){
            WebView web=find(controller.get().getWindow().getDecorView(),WebView.class);
            web.getWebViewClient().onReceivedError(web,request("http://127.0.0.1:2426/#remote"),null);assertTrue(controller.get().isFinishing());
        }
    }
    @Test public void slowConnectionExitsAndPhoneViewerDefaultsPortrait(){
        Intent intent=new Intent(RuntimeEnvironment.getApplication(),RemoteActivity.class).setData(Uri.parse("http://127.0.0.1:2427/#remote")).putExtra("phone",true);
        try(ActivityController<RemoteActivity> controller=Robolectric.buildActivity(RemoteActivity.class,intent).setup()){
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,controller.get().getRequestedOrientation());
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(7));assertTrue(controller.get().isFinishing());
        }
    }
    @Test public void lastRemoteTargetSurvivesActivityRecreationAndForeignPageCannotReplaceIt(){
        android.content.Context context=RuntimeEnvironment.getApplication();assertNull(RemoteActivity.lastConnection(context));
        Intent intent=new Intent(context,RemoteActivity.class).setData(Uri.parse("http://127.0.0.1:2427/#remote")).putExtra("phone",true);
        try(ActivityController<RemoteActivity> controller=Robolectric.buildActivity(RemoteActivity.class,intent).setup()){
            WebView web=find(controller.get().getWindow().getDecorView(),WebView.class);
            web.getWebViewClient().shouldOverrideUrlLoading(web,request("http://192.168.0.10:2427/native/paired"));assertNull(RemoteActivity.lastConnection(context));
            assertTrue(web.getWebViewClient().shouldOverrideUrlLoading(web,request("http://127.0.0.1:2427/native/paired")));
        }
        Intent restored=RemoteActivity.lastConnection(context);assertNotNull(restored);assertEquals(intent.getData(),restored.getData());assertTrue(restored.getBooleanExtra("phone",false));
        try(ActivityController<RemoteActivity> controller=Robolectric.buildActivity(RemoteActivity.class,restored).setup()){
            assertEquals(intent.getData().toString(),shadowOf(find(controller.get().getWindow().getDecorView(),WebView.class)).getLastLoadedUrl());
        }
    }
    @Test public void samePageAcceptsRootEmptyPathAndResumeChecksStatus() {
        android.content.Context context=RuntimeEnvironment.getApplication();
        Intent intent=new Intent(context,RemoteActivity.class).setData(Uri.parse("http://127.0.0.1:2427/#remote"));
        try(ActivityController<RemoteActivity> controller=Robolectric.buildActivity(RemoteActivity.class,intent).setup()){
            RemoteActivity activity=controller.get();
            WebView web=find(activity.getWindow().getDecorView(),WebView.class);
            assertFalse(web.getWebViewClient().shouldOverrideUrlLoading(web,request("http://127.0.0.1:2427")));
            assertTrue(web.getWebViewClient().shouldOverrideUrlLoading(web,request("http://127.0.0.1:2427/native/paired")));
            assertEquals("http://127.0.0.1:2427/#remote",RemoteActivity.lastConnection(context).getDataString());
            controller.pause();controller.resume();
            assertTrue(shadowOf(web).getLastEvaluatedJavascript().contains("feiqResume"));
        }
    }
    @Test public void darkThemeClearsLightSystemBarsAndLightThemeSetsThem() {
        int lightMask=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        Context context=RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings",Context.MODE_PRIVATE).edit().putBoolean("follow_system_theme",false).putBoolean("dark_mode",false).commit();
        Intent intent=new Intent(context,RemoteActivity.class).setData(Uri.parse("http://127.0.0.1:2427/#remote"));
        try(ActivityController<RemoteActivity> controller=Robolectric.buildActivity(RemoteActivity.class,intent).setup()){
            RemoteActivity activity=controller.get();
            assertEquals(android.graphics.Color.WHITE,((android.graphics.drawable.ColorDrawable)activity.getWindow().getDecorView().getBackground()).getColor());
            assertEquals(lightMask,activity.getWindow().getInsetsController().getSystemBarsAppearance()&lightMask);
            if(android.os.Build.VERSION.SDK_INT<35)assertEquals(android.graphics.Color.WHITE,activity.getWindow().getStatusBarColor());
        }
        context.getSharedPreferences("settings",Context.MODE_PRIVATE).edit().putBoolean("follow_system_theme",false).putBoolean("dark_mode",true).commit();
        try(ActivityController<RemoteActivity> controller=Robolectric.buildActivity(RemoteActivity.class,intent).setup()){
            RemoteActivity activity=controller.get();
            assertEquals(0xff17212b,((android.graphics.drawable.ColorDrawable)activity.getWindow().getDecorView().getBackground()).getColor());
            assertEquals(0,activity.getWindow().getInsetsController().getSystemBarsAppearance()&lightMask);
            if(android.os.Build.VERSION.SDK_INT<35){assertEquals(0xff17212b,activity.getWindow().getStatusBarColor());assertEquals(0xff17212b,activity.getWindow().getNavigationBarColor());}
        }
    }
    @Test public void shareTargetForcesPortraitAndBrowserIntentOpensShare() {
        Context context=RuntimeEnvironment.getApplication();
        Uri shareUrl=Uri.parse("http://127.0.0.1:2426/?access=01234567-89ab-cdef-0123-456789abcdef-01234567-89ab-cdef-0123-456789abcdef#share");
        Intent browser=ChatService.toolIntent(context,shareUrl,"peer1","share",false);
        assertEquals(Intent.ACTION_VIEW,browser.getAction());
        assertTrue(browser.hasCategory(Intent.CATEGORY_BROWSABLE));
        assertEquals(shareUrl,browser.getData());
        Intent remote=ChatService.toolIntent(context,Uri.parse("http://127.0.0.1:2426/#remote"),"peer1","remote",false);
        assertEquals(RemoteActivity.class.getName(),remote.getComponent().getClassName());
        Intent fallback=new Intent(context,RemoteActivity.class).setData(Uri.parse("http://127.0.0.1:2426/#share"));
        try(ActivityController<RemoteActivity> controller=Robolectric.buildActivity(RemoteActivity.class,fallback).setup()){
            RemoteActivity activity=controller.get();
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT,activity.getRequestedOrientation());
            WebView web=find(activity.getWindow().getDecorView(),WebView.class);
            assertTrue(web.getWebViewClient().shouldOverrideUrlLoading(web,request("http://127.0.0.1:2426/native/paired")));
            assertNull(RemoteActivity.lastConnection(context));
        }
    }
    private static WebResourceRequest request(String address){return new WebResourceRequest(){public Uri getUrl(){return Uri.parse(address);}public boolean isForMainFrame(){return true;}public boolean isRedirect(){return false;}public boolean hasGesture(){return true;}public String getMethod(){return "GET";}public java.util.Map<String,String> getRequestHeaders(){return java.util.Collections.emptyMap();}};}
    private static <T extends View> T find(View view,Class<T> type){if(type.isInstance(view))return type.cast(view);if(view instanceof ViewGroup)for(int i=0;i<((ViewGroup)view).getChildCount();i++){T match=find(((ViewGroup)view).getChildAt(i),type);if(match!=null)return match;}return null;}
}
