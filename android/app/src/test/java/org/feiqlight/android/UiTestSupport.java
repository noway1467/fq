package org.feiqlight.android;

import android.app.Dialog;
import android.content.*;
import android.graphics.*;
import android.os.Looper;
import android.view.*;
import android.widget.*;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.*;
import org.robolectric.annotation.*;
import java.io.*;
import java.lang.reflect.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

abstract class UiTestSupport {
    // Robolectric 不绘制厂商原生浮动工具栏；用可观测 ActionMode 核验真实 View 事件分发与生命周期。
    static final class SelectionMode extends ActionMode {
        final ActionMode.Callback callback; final Menu menu; final Context context; int finishes;
        SelectionMode(TextView owner,ActionMode.Callback callback) { this.callback=callback;context=owner.getContext();menu=new PopupMenu(context,owner).getMenu();assertTrue(callback.onCreateActionMode(this,menu)); }
        public void setTitle(CharSequence title) { } public void setTitle(int title) { }
        public void setSubtitle(CharSequence title) { } public void setSubtitle(int title) { }
        public void setCustomView(View view) { } public View getCustomView() { return null; }
        public void invalidate() { callback.onPrepareActionMode(this,menu); }
        public void finish() { finishes++;callback.onDestroyActionMode(this); }
        public Menu getMenu() { return menu; } public MenuInflater getMenuInflater() { return new MenuInflater(context); }
        public CharSequence getTitle() { return ""; } public CharSequence getSubtitle() { return ""; }
    }
    static void tap(java.util.function.Consumer<MotionEvent> dispatch,float x,float y) {
        long now=android.os.SystemClock.uptimeMillis();
        for(int action:new int[]{MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP}) { MotionEvent event=MotionEvent.obtain(now,now+10,action,x,y,0);try { dispatch.accept(event); } finally { event.recycle(); } }
        shadowOf(Looper.getMainLooper()).idle();
    }
    static int restoreStarts(android.app.Application application) {
        int count=0;Intent intent;
        // BIND_AUTO_CREATE 在 Robolectric 也记录一条无 action 的启动，不等于前台恢复请求。
        while((intent=shadowOf(application).getNextStartedService())!=null) if("restore".equals(intent.getAction())) count++;
        return count;
    }
    static Object field(Object object,String name) throws Exception { Field f=object.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(object); }
    @SuppressWarnings("unchecked") static void renderResolvedMessages(MainActivity activity,ChatService service,List<LanNode.Message> rows)throws Exception {
        String peer=(String)field(activity,"selected");Map<String,ChatService.FileProgress> progress=new HashMap<>((Map<String,ChatService.FileProgress>)field(service,"fileProgress"));
        ChatService.ChatPage page=((ExecutorService)field(service,"io")).submit(()->service.resolveChatPage(peer,rows,progress,()->true)).get(5,TimeUnit.SECONDS);
        invoke(activity,"renderChatPage",ChatService.ChatPage.class,page);
    }
    static Object invoke(Object object,String name,Class<?> type,Object value) throws Exception { Method m=object.getClass().getDeclaredMethod(name,type); m.setAccessible(true); return m.invoke(object,value); }
    static void awaitFileQuery(MainActivity activity)throws Exception {
        ((java.util.concurrent.ExecutorService)field(activity,"fileQueries")).submit(()->{}).get(5,java.util.concurrent.TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
    }
    static void settle(ChatService service) throws Exception {
        ExecutorService io=(ExecutorService)field(service,"io");
        ExecutorService archive=(ExecutorService)field(service,"archive");
        for(int i=0;i<3;i++) { io.submit(()->{}).get(5,TimeUnit.SECONDS);archive.submit(()->{}).get(5,TimeUnit.SECONDS); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)); }
    }
    static void screenshot(MainActivity activity,String name) throws Exception {
        View view=(View)field(activity,"root");
        view.measure(View.MeasureSpec.makeMeasureSpec(786,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(1704,View.MeasureSpec.EXACTLY)); view.layout(0,0,786,1704);
        Bitmap bitmap=Bitmap.createBitmap(786,1704,Bitmap.Config.ARGB_8888); view.draw(new Canvas(bitmap));
        File dir=new File(System.getProperty("feiq.previewDir")); if(!dir.isDirectory()&&!dir.mkdirs()) throw new IOException("无法创建渲染输出目录");
        try(OutputStream stream=new FileOutputStream(new File(dir,name+".png"))) { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,stream)); }
        bitmap.recycle();
    }
    static ScrollView findScroller(View view) {
        if(view instanceof ScrollView) return (ScrollView)view;
        if(view instanceof ViewGroup) for(int i=0;i<((ViewGroup)view).getChildCount();i++) { ScrollView found=findScroller(((ViewGroup)view).getChildAt(i)); if(found!=null) return found; }
        return null;
    }
    static java.util.List<View> descendants(View root) {
        java.util.List<View> all=new ArrayList<>();all.add(root);
        if(root instanceof ViewGroup) for(int i=0;i<((ViewGroup)root).getChildCount();i++) all.addAll(descendants(((ViewGroup)root).getChildAt(i)));
        return all;
    }
    static void measure(View view,int width,int height,boolean exact) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,exact?View.MeasureSpec.EXACTLY:View.MeasureSpec.AT_MOST));
        view.layout(0,0,view.getMeasuredWidth(),view.getMeasuredHeight());
    }
    static void snapshotView(View view,String name)throws Exception {
        Bitmap image=Bitmap.createBitmap(view.getWidth(),view.getHeight(),Bitmap.Config.ARGB_8888);Canvas canvas=new Canvas(image);canvas.translate(-view.getScrollX(),-view.getScrollY());view.draw(canvas);
        try(OutputStream output=new FileOutputStream(new File(System.getProperty("feiq.previewDir"),name+".png"))){assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,output));}finally{image.recycle();}
    }
    static void dialogScreenshot(android.app.Dialog dialog,String name) throws Exception {
        View view=dialog.getWindow().getDecorView(); view.measure(View.MeasureSpec.makeMeasureSpec(786,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(1704,View.MeasureSpec.AT_MOST));
        int height=view.getMeasuredHeight(); view.layout(0,0,786,height); Bitmap bitmap=Bitmap.createBitmap(786,height,Bitmap.Config.ARGB_8888); view.draw(new Canvas(bitmap));
        try(OutputStream stream=new FileOutputStream(new File(System.getProperty("feiq.previewDir"),name+".png"))) { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,stream)); } bitmap.recycle();
    }
    static void clickDialogButton(String label) {
        android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();Button button=(Button)descendants(dialog.getWindow().getDecorView()).stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals(label)).findFirst().get();button.performClick();
    }
}
