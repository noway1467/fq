package org.feiqlight.android;

import android.app.*;
import android.content.*;
import android.content.ClipboardManager;
import android.graphics.*;
import android.os.Looper;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="zh-rCN-xhdpi")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
public final class MessagePopupTest {
    private static Object field(Object owner,String name)throws Exception {Field field=owner.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(owner);}
    private static Object invoke(Object owner,String name,Class<?>[] types,Object... values)throws Exception {Method method=owner.getClass().getDeclaredMethod(name,types);method.setAccessible(true);return method.invoke(owner,values);}
    private static List<View> views(View root){List<View> result=new ArrayList<>();result.add(root);if(root instanceof ViewGroup)for(int index=0;index<((ViewGroup)root).getChildCount();index++)result.addAll(views(((ViewGroup)root).getChildAt(index)));return result;}
    private static Button button(PopupWindow popup,String label){return (Button)views(popup.getContentView()).stream().filter(view->view instanceof Button&&label.contentEquals(((Button)view).getText())).findFirst().orElseThrow();}
    private static void measure(View root,int width,int height){root.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));root.layout(0,0,width,height);}
    private static void save(View view,String name)throws Exception {
        Bitmap image=Bitmap.createBitmap(view.getWidth(),view.getHeight(),Bitmap.Config.ARGB_8888);
        try {view.draw(new Canvas(image));File folder=new File(System.getProperty("feiq.previewDir"));assertTrue(folder.isDirectory()||folder.mkdirs());try(OutputStream output=new FileOutputStream(new File(folder,name+".png"))){assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,output));}}
        finally{image.recycle();}
    }
    // 宿主模拟不绘制系统选区手柄；这里执行原生 View 的 ActionMode 回调，设备上另验真实手柄。
    private static final class Mode extends ActionMode {
        final ActionMode.Callback callback;final Menu menu;final Context context;int finishes;
        Mode(TextView owner){callback=owner.getCustomSelectionActionModeCallback();context=owner.getContext();menu=new PopupMenu(context,owner).getMenu();assertTrue(callback.onCreateActionMode(this,menu));}
        public void setTitle(CharSequence value){}public void setTitle(int value){}public void setSubtitle(CharSequence value){}public void setSubtitle(int value){}
        public void setCustomView(View view){}public View getCustomView(){return null;}
        public void invalidate(){callback.onPrepareActionMode(this,menu);}public void finish(){finishes++;callback.onDestroyActionMode(this);}
        public Menu getMenu(){return menu;}public MenuInflater getMenuInflater(){return new MenuInflater(context);}public CharSequence getTitle(){return "";}public CharSequence getSubtitle(){return "";}
    }
    private static final class Session implements AutoCloseable {
        final ServiceController<ChatService> serviceController;
        final ActivityController<MainActivity> activityController;
        final ChatService service;final MainActivity activity;
        final LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32421"),"popup","test","菜单测试","");
        final LanNode.Message message=new LanNode.Message();
        File received;
        Session(boolean dark,boolean file)throws Exception {
            Context context=RuntimeEnvironment.getApplication();context.getSharedPreferences("settings",0).edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).putBoolean("auto_receive",false).putBoolean("dark_mode",dark).putString("accent","blue").commit();
            serviceController=Robolectric.buildService(ChatService.class).create();service=serviceController.get();
            shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
            message.number=dark?12:11;message.time=System.currentTimeMillis();message.text="中文 English 😀\n第二行可以局部复制";message.state="已收到";
            if(file){Protocol.Attachment attachment=new Protocol.Attachment(0,"received.txt",3,1);attachment.sha256=SecureIdentity.hash(new byte[]{1,2,3});message.files.add(attachment);received=service.receivedFile(peer,message.number,attachment);Files.createDirectories(received.toPath().getParent());Files.write(received.toPath(),new byte[]{1,2,3});}
            service.incoming(peer,message,false);settle();
            if(file)service.io.submit(()->service.store.transfer(ChatService.fileKey(peer.id(),message.number,0,false),peer.id(),message.number,100,"已保存")).get(5,TimeUnit.SECONDS);
            activityController=Robolectric.buildActivity(MainActivity.class).setup();activity=activityController.get();settle();
            invoke(activity,"open",new Class<?>[]{String.class},peer.id());settle();measure(activity.getWindow().getDecorView(),786,1704);
        }
        void settle()throws Exception {for(int index=0;index<8;index++){service.io.submit(()->{}).get(5,TimeUnit.SECONDS);shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40));Thread.sleep(5);}}
        View bubble()throws Exception {return (View)((Map<?,?>)field(activity,"messageViews")).get(message.number+":false");}
        TextView text()throws Exception {return (TextView)views(bubble()).stream().filter(view->view instanceof TextView&&message.text.contentEquals(((TextView)view).getText())).findFirst().orElseThrow();}
        PopupWindow popup()throws Exception {return (PopupWindow)field(activity,"messageActionPopup");}
        @Override public void close(){activityController.pause().stop().destroy();serviceController.destroy();}
    }
    @Test public void selectionAndFloatingMenuCopyCurrentRangeInBothThemes()throws Exception {
        for(boolean dark:new boolean[]{false,true})try(Session session=new Session(dark,false)) {
            TextView text=session.text();Mode mode=new Mode(text);PopupWindow popup=session.popup();assertTrue(popup.isShowing());assertEquals(0,mode.menu.size());
            assertFalse((Boolean)field(session.activity,"selectingMessages"));assertEquals(0,text.getSelectionStart());assertEquals(text.length(),text.getSelectionEnd());
            assertEquals(Arrays.asList("复制","转发","引用","删除消息","多选"),views(popup.getContentView()).stream().filter(view->view instanceof Button).map(view->((Button)view).getText().toString()).collect(java.util.stream.Collectors.toList()));
            measure(popup.getContentView(),popup.getWidth(),popup.getHeight());
            List<View> cells=views(popup.getContentView()).stream().filter(view->view instanceof Button).collect(java.util.stream.Collectors.toList());
            for(int index=0;index<cells.size();index++){Rect first=new Rect();cells.get(index).getHitRect(first);for(int other=index+1;other<cells.size();other++){Rect next=new Rect();cells.get(other).getHitRect(next);assertFalse("菜单动作重叠",Rect.intersects(first,next));}}
            save(popup.getContentView(),"android-message-popup-"+(dark?"dark":"light"));
            int start=3,end=session.message.text.length()-3;Selection.setSelection((Spannable)text.getText(),start,end);mode.invalidate();
            button(popup,"复制").performClick();
            assertEquals(session.message.text.substring(start,end),session.activity.getSystemService(ClipboardManager.class).getPrimaryClip().getItemAt(0).getText().toString());
            assertFalse(popup.isShowing());assertEquals(1,mode.finishes);
        }
    }
    @Test public void blankBubbleLongPressOpensMenuAndMultiSelectionIsExplicit()throws Exception {
        try(Session session=new Session(false,false)) {
            assertTrue(session.bubble().performLongClick());session.settle();PopupWindow popup=session.popup();assertNotNull(popup);assertTrue(popup.isShowing());
            assertFalse("长按直接进入多选",(Boolean)field(session.activity,"selectingMessages"));
            button(popup,"多选").performClick();assertTrue((Boolean)field(session.activity,"selectingMessages"));
            assertEquals(Collections.singleton(session.message.number+":false"),field(session.activity,"messageMarks"));assertFalse(popup.isShowing());
        }
    }
    @Test public void switchingConversationClosesOldSelectionWithoutAffectingNewMode()throws Exception {
        try(Session session=new Session(false,false)) {
            Mode old=new Mode(session.text());PopupWindow first=session.popup();invoke(session.activity,"open",new Class<?>[]{String.class},"");assertFalse(first.isShowing());assertEquals(1,old.finishes);
            invoke(session.activity,"open",new Class<?>[]{String.class},session.peer.id());session.settle();measure(session.activity.getWindow().getDecorView(),786,1704);
            Mode current=new Mode(session.text());PopupWindow next=session.popup();old.callback.onDestroyActionMode(old);
            assertSame(current,field(session.activity,"selectionMode"));assertTrue(next.isShowing());
        }
    }
    @Test public void fileDeletionMenuKeepsConfirmationAndProtectsOutgoingOriginal()throws Exception {
        try(Session session=new Session(false,true)) {
            invoke(session.activity,"messageActions",new Class<?>[]{LanNode.Message.class,LanNode.Peer.class},session.message,session.peer);PopupWindow popup=session.popup();assertTrue(button(popup,"删除文件").isEnabled());
            button(popup,"删除文件").performClick();Dialog confirm=org.robolectric.shadows.ShadowDialog.getLatestDialog();assertTrue(confirm.isShowing());
            View cancel=views(confirm.getWindow().getDecorView()).stream().filter(view->view instanceof Button&&"取消".contentEquals(((Button)view).getText())).findFirst().orElseThrow();cancel.performClick();assertTrue(session.received.isFile());
            session.message.outgoing=true;invoke(session.activity,"messageActions",new Class<?>[]{LanNode.Message.class,LanNode.Peer.class},session.message,session.peer);popup=session.popup();
            assertFalse("发送原文件暴露删除入口",views(popup.getContentView()).stream().anyMatch(view->view instanceof Button&&"删除文件".contentEquals(((Button)view).getText())));
        }
    }
    @Test public void pendingFileRejectIsTopLevelAndMenuStaysNearBubble()throws Exception {
        try(Session session=new Session(false,false)) {
            Protocol.Attachment file=new Protocol.Attachment(0,"待接收.txt",12,1);session.message.files.add(file);
            invoke(session.activity,"messageActions",new Class<?>[]{LanNode.Message.class,LanNode.Peer.class},session.message,session.peer);
            PopupWindow popup=session.popup();assertTrue(button(popup,"拒绝这批").isEnabled());
            Rect anchor=new Rect();session.bubble().getGlobalVisibleRect(anchor);
            measure(popup.getContentView(),popup.getWidth(),popup.getHeight());
            WindowManager.LayoutParams position=(WindowManager.LayoutParams)popup.getContentView().getRootView().getLayoutParams();
            int[] origin=new int[2];session.bubble().getRootView().getLocationOnScreen(origin);int top=position.y+origin[1];
            int gap=Math.min(Math.abs(top-anchor.bottom),Math.abs(anchor.top-top-popup.getHeight()));
            assertTrue("菜单距离气泡过远："+gap+"，气泡="+anchor+"，菜单top="+top,gap<=session.activity.dp(8));
            button(popup,"拒绝这批").performClick();Dialog confirm=org.robolectric.shadows.ShadowDialog.getLatestDialog();assertTrue(confirm.isShowing());
            assertTrue(views(confirm.getWindow().getDecorView()).stream().anyMatch(view->view instanceof Button&&"拒绝这批文件".contentEquals(((Button)view).getText())));
            confirm.dismiss();session.message.outgoing=true;
            invoke(session.activity,"messageActions",new Class<?>[]{LanNode.Message.class,LanNode.Peer.class},session.message,session.peer);
            assertFalse(views(session.popup().getContentView()).stream().anyMatch(view->view instanceof Button&&"拒绝这批".contentEquals(((Button)view).getText())));
        }
    }
    @Test public void englishMessagePopupUsesConciseSingleLineLabelsWithoutClipping()throws Exception {
        Context app=RuntimeEnvironment.getApplication();
        app.getSharedPreferences("settings",0).edit().putString("language","en").commit();
        try(Session session=new Session(false,true)) {
            assertEquals("Clipboard text received from bphone", I18n.dynamic("已收到 bphone 推送的剪贴板文本"));
            assertEquals("[File] demo.png", I18n.preview("[文件] demo.png"));
            invoke(session.activity,"messageActions",new Class<?>[]{LanNode.Message.class,LanNode.Peer.class},session.message,session.peer);
            PopupWindow popup=session.popup();
            assertTrue(popup.isShowing());
            measure(popup.getContentView(),popup.getWidth(),popup.getHeight());
            List<Button> buttons=views(popup.getContentView()).stream()
                    .filter(view->view instanceof Button)
                    .map(view->(Button)view)
                    .collect(java.util.stream.Collectors.toList());
            assertEquals(
                    Arrays.asList("Copy","Forward","Reply","Delete","Del File","Select","Files"),
                    buttons.stream().map(b->b.getText().toString()).collect(java.util.stream.Collectors.toList()));
            for(Button btn:buttons) {
                assertTrue("英文弹窗按钮应保持单行：" + btn.getText(), btn.getLineCount() <= 1);
                assertTrue("英文弹窗按钮宽度不足：" + btn.getText(), btn.getWidth() > 0 && btn.getHeight() > 0);
            }
            for(int i=0;i<buttons.size();i++) {
                Rect a=new Rect();buttons.get(i).getHitRect(a);
                for(int j=i+1;j<buttons.size();j++) {
                    Rect b=new Rect();buttons.get(j).getHitRect(b);
                    assertFalse("英文弹窗按钮重叠", Rect.intersects(a,b));
                }
            }
        } finally {
            app.getSharedPreferences("settings",0).edit().putString("language","zh").commit();
            I18n.setLanguage(I18n.ZH);
        }
    }
}
