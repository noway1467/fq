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
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, qualifiers="w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class UiSettingsFlowTest extends UiTestSupport {
    @Test @Config(qualifiers="w320dp-h640dp-xhdpi") public void ownAvatarOpensFullPageMenuAndSettingsWithoutHeaderTitle()throws Exception {
        for(boolean dark:new boolean[]{false,true}){
            Context context=RuntimeEnvironment.getApplication();context.getSharedPreferences("settings",0).edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).putBoolean("dark_mode",dark).putBoolean("follow_system_theme",false).putString("avatar","builtin:5").commit();
            ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
            shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
            try(ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup()){
                MainActivity activity=ac.get();settle(service);View root=(View)field(activity,"root");measure(root,640,1280,true);
                TextView avatar=(TextView)field(activity,"ownAvatar");assertTrue(avatar.isShown());assertEquals("builtin:5",((AvatarDrawable)avatar.getBackground()).avatarValue());
                assertEquals(View.GONE,((TextView)field(activity,"title")).getVisibility());assertEquals("0 人在线",((TextView)field(activity,"subtitle")).getText().toString());
                assertTrue(avatar.getWidth()>=activity.dp(48));snapshotView(root,"home-avatar-"+dark);
                avatar.performClick();Dialog menu=org.robolectric.shadows.ShadowDialog.getLatestDialog();assertEquals(-1,menu.getWindow().getAttributes().height);assertEquals(-1,menu.getWindow().getAttributes().width);
                View decor=menu.getWindow().getDecorView();measure(decor,640,1280,true);
                assertTrue("菜单必须保留设置入口",descendants(decor).stream().anyMatch(view->view instanceof Button&&"设置".contentEquals(((Button)view).getText())));
                List<String> labels=new ArrayList<>();for(View view:descendants(decor))if(view instanceof Button)labels.add(((Button)view).getText().toString());
                assertEquals(labels.indexOf("设置")+1,labels.indexOf("关于"));assertFalse(labels.contains("检查更新"));
                View portrait=descendants(decor).stream().filter(view->"个人头像，打开设置".contentEquals(view.getContentDescription()==null?"":view.getContentDescription())).findFirst().orElseThrow();
                assertTrue(portrait.getHeight()>=activity.dp(100));assertEquals(((View)portrait.getParent()).getWidth()/2,portrait.getLeft()+portrait.getWidth()/2,1);snapshotView(decor,"menu-avatar-"+dark);
                portrait.performClick();assertFalse(menu.isShowing());Dialog settings=org.robolectric.shadows.ShadowDialog.getLatestDialog();assertTrue(settings.isShowing());assertEquals(-1,settings.getWindow().getAttributes().height);
                View settingsRoot=settings.getWindow().getDecorView();measure(settingsRoot,640,1280,true);View panel=settingsRoot.findViewWithTag("settings-full-page");assertNotNull(panel);assertTrue(panel.getHeight()>=activity.dp(600));
                Button save=(Button)descendants(settingsRoot).stream().filter(view->view instanceof Button&&"保存".contentEquals(((Button)view).getText())).findFirst().orElseThrow();
                ViewGroup footer=(ViewGroup)save.getParent();
                for(int width:new int[]{640,786}) {
                    save.setTextSize(20);measure(settingsRoot,width,1280,true);
                    assertEquals(footer.getWidth()-footer.getPaddingLeft()-footer.getPaddingRight(),save.getWidth());
                    assertEquals(footer.getPaddingLeft(),save.getLeft());assertTrue(save.getHeight()>=activity.dp(48));
                }
                measure(settingsRoot,640,1280,true);
                assertFalse("首次打开不应创建外观预览",descendants(settingsRoot).stream().anyMatch(view->view instanceof TextView&&"今天也保持联系".contentEquals(((TextView)view).getText())));
                clickDialogButton("文件");measure(settingsRoot,640,1280,true);snapshotView(settingsRoot,"settings-full-page-"+dark);descendants(settingsRoot).stream().filter(view->"关闭设置".contentEquals(view.getContentDescription()==null?"":view.getContentDescription())).findFirst().orElseThrow().performClick();
                context.getSharedPreferences("settings",0).edit().putString("avatar","builtin:8").commit();activity.changed();assertEquals("builtin:8",((AvatarDrawable)avatar.getBackground()).avatarValue());
            }finally{sc.destroy();}
        }
    }
    @Test public void shizukuPanelShowsPermissionStateAndKeepsSwitchAcrossReopen() throws Exception {
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(service, ChatService.class), service.onBind(new Intent()));
        try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = ac.get();
            settle(service);
            Method open = MainActivity.class.getDeclaredMethod("showShizukuClipboard");
            open.setAccessible(true);
            open.invoke(activity);
            Dialog dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog();
            View root = dialog.getWindow().getDecorView();
            Switch toggle = (Switch) descendants(root).stream().filter(view -> view instanceof Switch
                    && "使用 Shizuku 后台读取剪贴板".contentEquals(view.getContentDescription())).findFirst().get();
            assertFalse(toggle.isChecked());
            toggle.setChecked(true);
            assertTrue(service.shizukuClipboard.enabled());
            assertTrue(descendants(root).stream().filter(view -> view instanceof TextView)
                    .anyMatch(view -> ((TextView) view).getText().toString().contains("等待 Shizuku")));
            dialog.dismiss();
            open.invoke(activity);
            dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog();
            root = dialog.getWindow().getDecorView();
            toggle = (Switch) descendants(root).stream().filter(view -> view instanceof Switch
                    && "使用 Shizuku 后台读取剪贴板".contentEquals(view.getContentDescription())).findFirst().get();
            assertTrue(toggle.isChecked());
            toggle.setChecked(false);
            assertFalse(service.shizukuClipboard.enabled());
            dialog.dismiss();
        } finally {
            sc.destroy();
        }
    }
    @Test @org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
    public void conversationClipboardSyncHasIconAndConfirmsTrustBeforeEnabling()throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        LanNode.Listener listener=new LanNode.Listener(){public void peersChanged(){}public void error(String value){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){}};
        int portA=TestPorts.chat(),portB=TestPorts.chat();
        try(LanNode a=new LanNode(portA,true,"sync-ui-a","host","本机","",listener);
            LanNode b=new LanNode(portB,true,"sync-ui-b","host","对端","",listener);
            ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup()){
            TlsFilePeer.enable(a);TlsFilePeer.enable(b);a.start();b.start();a.probe(LanNode.endpoint("127.0.0.1:"+portB));
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(a.peers().isEmpty()&&System.nanoTime()<end)Thread.sleep(20);
            LanNode.Peer peer=a.peers().get(0);service.node=a;
            MainActivity activity=ac.get();settle(service);
            ChatStore.Conversation conv=new ChatStore.Conversation();conv.peer=peer;
            Method open=MainActivity.class.getDeclaredMethod("conversationMenu",ChatStore.Conversation.class);open.setAccessible(true);open.invoke(activity,conv);
            Dialog menu=org.robolectric.shadows.ShadowDialog.getLatestDialog();View root=menu.getWindow().getDecorView();
            Switch sync=(Switch)descendants(root).stream().filter(v->v instanceof Switch&&"剪贴板同步".contentEquals(((Switch)v).getText())).findFirst().get();
            assertTrue("剪贴板同步缺少菜单图标",sync.getCompoundDrawables()[0] instanceof MenuIcon);
            assertFalse(sync.isChecked());
            sync.setChecked(true);
            Dialog confirm=org.robolectric.shadows.ShadowDialog.getLatestDialog();assertNotSame(menu,confirm);
            assertFalse("确认前不应保持勾选",sync.isChecked());assertFalse(service.clipboardSync.enabled(peer));
            Button cancel=(Button)descendants(confirm.getWindow().getDecorView()).stream().filter(v->v instanceof Button&&"取消".contentEquals(((Button)v).getText())).findFirst().get();
            cancel.performClick();assertFalse(service.clipboardSync.enabled(peer));assertFalse(sync.isChecked());
            sync.setChecked(true);confirm=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            Button accept=(Button)descendants(confirm.getWindow().getDecorView()).stream().filter(v->v instanceof Button&&"确认信任".contentEquals(((Button)v).getText())).findFirst().get();
            accept.performClick();
            long wait=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(!service.clipboardSync.enabled(peer)&&System.nanoTime()<wait){shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20));Thread.sleep(10);}
            assertTrue("未配对设备确认后应自动完成配对并开启同步",service.clipboardSync.enabled(peer));assertTrue(sync.isChecked());
            sync.setChecked(false);assertFalse(service.clipboardSync.enabled(peer));
            sync.setChecked(true);confirm=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            accept=(Button)descendants(confirm.getWindow().getDecorView()).stream().filter(v->v instanceof Button&&"确认信任".contentEquals(((Button)v).getText())).findFirst().get();
            accept.performClick();assertTrue(service.clipboardSync.enabled(peer));assertTrue(sync.isChecked());
            sync.setChecked(false);assertFalse(service.clipboardSync.enabled(peer));
            menu.dismiss();
            Method openSettings=MainActivity.class.getDeclaredMethod("settings");openSettings.setAccessible(true);openSettings.invoke(activity);
            Dialog settingsDialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            assertTrue("设置页不应再保留重复的剪贴板全局推送开关",descendants(settingsDialog.getWindow().getDecorView()).stream().filter(v->v instanceof Switch).noneMatch(v->((Switch)v).getText().toString().contains("允许已信任设备推送")));
            settingsDialog.dismiss();
        }finally{service.node=null;sc.destroy();}
    }
    @Test public void addContactActionsKeepGapsInBothThemes()throws Exception {
        for(boolean dark:new boolean[]{false,true}){
            Context context=RuntimeEnvironment.getApplication();context.getSharedPreferences("settings",0).edit().putBoolean("auto_connect",false).putBoolean("dark_mode",dark).putBoolean("follow_system_theme",false).commit();
            ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
            shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
            LanNode.Listener listener=new LanNode.Listener(){public void peersChanged(){}public void error(String value){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){}};
            try(LanNode node=new LanNode(TestPorts.chat(),true,"add-contact","host","测试","",listener);ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup()){
                TlsFilePeer.enable(node);node.start();service.node=node;MainActivity activity=ac.get();settle(service);
                Method add=MainActivity.class.getDeclaredMethod("addPeer");add.setAccessible(true);add.invoke(activity);Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();View decor=dialog.getWindow().getDecorView();measure(decor,720,1300,true);
                Button scan=(Button)descendants(decor).stream().filter(v->v instanceof Button&&"扫一扫 / 从图片识别".contentEquals(((Button)v).getText())).findFirst().get();
                Button own=(Button)descendants(decor).stream().filter(v->v instanceof Button&&"我的连接二维码".contentEquals(((Button)v).getText())).findFirst().get();
                LinearLayout body=(LinearLayout)scan.getParent();View input=body.getChildAt(body.indexOfChild(scan)-1);
                assertTrue(scan.getTop()-input.getBottom()>=activity.dp(12));assertTrue(own.getTop()-scan.getBottom()>=activity.dp(10));
                snapshotView(decor,"android-add-contact-"+(dark?"dark":"light"));
                checkPairingWindow(service, node, dialog, own, dark);
                dialog.dismiss();
            }finally{service.node=null;sc.destroy();}
        }
    }
    private static void checkPairingWindow(ChatService service, LanNode node, Dialog address, Button own, boolean dark)
            throws Exception {
        service.getSharedPreferences("settings", 0).edit().putString("device_id", "a".repeat(32)).commit();
        var link = new LanNetwork.LocalLink((java.net.Inet4Address) java.net.InetAddress.getByName("192.168.1.8"), 24);
        service.lanNetwork = new LanNetwork(null, () -> List.of(
                new LanNetwork.LocalInterface("ap0", true, false, false, false, List.of(link))));
        EditText input = (EditText) descendants(address.getWindow().getDecorView()).stream()
                .filter(v -> v instanceof EditText).findFirst().orElseThrow();
        input.setText("保留 English 123");
        @SuppressWarnings("unchecked") AtomicReference<Runnable> callback =
                (AtomicReference<Runnable>) field(field(node, "sessions"), "scannedPairingCompleted");
        own.performClick();
        own.performClick();
        service.discovery.submit(() -> { }).get(5, TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        Dialog first = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertNotSame(address, first);
        assertTrue(first.isShowing());
        Runnable old = callback.get();
        assertNotNull(old);
        dialogScreenshot(first, "android-pairing-qr-" + (dark ? "dark" : "light"));
        first.dismiss();
        shadowOf(Looper.getMainLooper()).idle();
        assertNull(callback.get());
        own.performClick();
        service.discovery.submit(() -> { }).get(5, TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        Dialog current = org.robolectric.shadows.ShadowDialog.getLatestDialog();
        assertNotSame(first, current);
        old.run();
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue("旧配对回调关闭了重开的二维码", current.isShowing());
        Runnable completed = callback.get();
        assertNotNull(completed);
        service.discovery.submit(completed).get(5, TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        assertFalse(current.isShowing());
        assertNull(callback.get());
        assertTrue(address.isShowing());
        assertEquals("保留 English 123", input.getText().toString());
    }

    @Test public void settingsTabsShowOnlySelectedPageAndKeepUnsavedChanges() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();android.app.Dialog dialog=null;
        try {
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();View decor=dialog.getWindow().getDecorView();
            EditText name=(EditText)descendants(decor).stream().filter(v->"昵称".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get();name.setText("Tab 未保存昵称");
            String[] names={"通用","外观","文件","诊断","关于"};
            for(int i=0;i<names.length;i++) {
                clickDialogButton(names[i]);for(int j=0;j<names.length;j++){View page=decor.findViewWithTag("settings-page:"+j);assertEquals(j==i?View.VISIBLE:View.GONE,page.getVisibility());assertEquals(i==j,decor.findViewWithTag("settings-tab:"+j).isSelected());}
                assertEquals("Tab 未保存昵称",name.getText().toString());dialogScreenshot(dialog,"android-settings-tab-"+i);
            }
            clickDialogButton("外观");Switch dark=(Switch)descendants(decor).stream().filter(v->v instanceof Switch&&"夜间模式".contentEquals(((Switch)v).getText())).findFirst().get();dark.setChecked(true);
            name.setText("");clickDialogButton("诊断");clickDialogButton("保存");assertTrue(dialog.isShowing());assertEquals(View.VISIBLE,decor.findViewWithTag("settings-page:0").getVisibility());assertNotNull(name.getError());
            name.setText("已保存昵称");clickDialogButton("文件");clickDialogButton("保存");assertFalse(dialog.isShowing());assertEquals("已保存昵称",activity.getSharedPreferences("settings",0).getString("name",""));assertTrue(activity.getSharedPreferences("settings",0).getBoolean("dark_mode",false));
            settings.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();decor=dialog.getWindow().getDecorView();for(int i=0;i<names.length;i++){clickDialogButton(names[i]);dialogScreenshot(dialog,"android-settings-tab-"+i+"-dark");}
            measure(decor,640,600,true);View navigation=decor.findViewWithTag("settings-navigation");assertEquals(View.VISIBLE,navigation.getVisibility());
            Button save=(Button)descendants(decor).stream().filter(v->v instanceof Button&&"保存".contentEquals(((Button)v).getText())).findFirst().get();
            int[] position=new int[2];save.getLocationInWindow(position);assertTrue("窄屏保存按钮超出窗口",position[1]>=0&&position[1]+save.getHeight()<=decor.getHeight());
            clickDialogButton("外观");SeekBar size=(SeekBar)descendants(decor).stream().filter(v->v instanceof SeekBar).findFirst().get();assertEquals((int)(Integer)field(activity,"BLUE"),size.getThumbTintList().getDefaultColor());
            measure(decor,640,600,true);snapshotView(decor,"android-settings-tabs-compact");
            EditText cancelled=(EditText)descendants(decor).stream().filter(v->v instanceof EditText&&"昵称".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get();cancelled.setText("取消不保存");
            dialog.dismiss();assertEquals("已保存昵称",activity.getSharedPreferences("settings",0).getString("name",""));
        } finally {if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void filesSettingsActionsFitNarrowScreensAndLargeText()throws Exception {
        android.app.Application context=RuntimeEnvironment.getApplication();context.getSharedPreferences("settings",0).edit().putBoolean("connection_enabled",false).putBoolean("auto_connect",false).commit();
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService source=sc.get();
        shadowOf(context).setComponentNameAndServiceForBindService(new ComponentName(source,ChatService.class),source.onBind(new Intent()));
        try(ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity=ac.get();settle(source);
            for(boolean dark:new boolean[]{false,true}) {
                context.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",dark).putBoolean("follow_system_theme",false).commit();
                Method theme=MainActivity.class.getDeclaredMethod("applyTheme");theme.setAccessible(true);theme.invoke(activity);
                Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);
                android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
                try {
                    View decor=dialog.getWindow().getDecorView();clickDialogButton("文件");
                    View files=decor.findViewWithTag("settings-page:2");
                    String[] names = {"选择保存文件夹", "恢复默认目录", "打开保存文件夹", "迁移应用内已接收文件",
                            "按条件清理聊天记录", "聊天记录保存、导入与导出", "清理已接收文件", "清理发送缓存"};
                    List<Button> actions=new ArrayList<>();
                    for(String name:names)actions.add((Button)descendants(files).stream().filter(view->view instanceof Button&&name.contentEquals(((Button)view).getText())).findFirst().orElseThrow());
                    TextView location=(TextView)descendants(files).stream().filter(view->"文件保存目录".contentEquals(view.getContentDescription()==null?"":view.getContentDescription())).findFirst().orElseThrow();
                    assertEquals("Download/FeiQ",location.getText().toString());
                    for(int width:new int[]{786,640}) {
                        if(width==640)for(Button action:actions)action.setTextSize(20);
                        measure(decor,width,1100,true);
                        for(Button action:actions) {
                            assertTrue(action.getText().toString(),action.getWidth()>0&&action.getRight()<=((View)action.getParent()).getWidth());
                            assertNotNull(action.getLayout());
                            for(int line=0;line<action.getLayout().getLineCount();line++)assertEquals(action.getText().toString(),0,action.getLayout().getEllipsisCount(line));
                            assertTrue(action.getText().toString(),action.getHeight()>=action.getLayout().getHeight()+action.getCompoundPaddingTop()+action.getCompoundPaddingBottom());
                        }
                        snapshotView(decor,"android-files-top-"+width+"-"+dark);
                        ScrollView scroll=(ScrollView)descendants(decor).stream().filter(view->view instanceof ScrollView).findFirst().orElseThrow();
                        scroll.scrollTo(0,location.getTop());snapshotView(decor,"android-files-directory-"+width+"-"+dark);
                        scroll.scrollTo(0,files.getHeight());snapshotView(decor,"android-files-storage-"+width+"-"+dark);scroll.scrollTo(0,0);
                    }
                    clickDialogButton("诊断");for(Button action:actions)assertFalse(action.isShown());
                    clickDialogButton("文件");assertTrue(actions.get(0).isShown());
                }finally{dialog.dismiss();}
            }
        }finally{sc.destroy();}
    }
    @Test public void clearReceivedExplainsSingleFile() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();android.app.Dialog dialog=null;
        try {
            settle(service);File received=new File(activity.getFilesDir(),"received");assertTrue(received.isDirectory()||received.mkdirs());
            File exported=new File(received,"a".repeat(64)),internal=new File(received,"b".repeat(64)),staged=new File(activity.getFilesDir(),"offers/staged/说明.txt");
            java.nio.file.Files.write(exported.toPath(),new byte[1500]);java.nio.file.Files.write(internal.toPath(),new byte[600]);assertTrue(staged.getParentFile().mkdirs());java.nio.file.Files.write(staged.toPath(),new byte[10]);
            FileFeaturesTest.Docs docs=FileFeaturesTest.provider(activity);ReceivedStorage storage=new ReceivedStorage(activity);storage.choose(android.net.Uri.parse("content://feiq.documents/tree/root"),Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);android.net.Uri saved=storage.save(exported,"已接收.txt",new LanNode.Transfer());assertFalse(exported.exists());
            String unrelated=docs.createDocument("root","text/plain","用户文件.txt");java.nio.file.Files.write(docs.files.get(unrelated).toPath(),new byte[]{9});
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();View panel=dialog.getWindow().getDecorView();
            assertFalse(descendants(panel).stream().anyMatch(v->v instanceof Switch&&"另存后清理应用内副本".contentEquals(((Switch)v).getText())));
            java.util.function.Consumer<String> press=label->((Button)descendants(panel).stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals(label)).findFirst().get()).performClick();
            // 外观预览与实际主题同表取色：发出样例为发出气泡色，底色为聊天背景。
            clickDialogButton("外观");
            TextView sampleOut=(TextView)descendants(panel).stream().filter(v->v instanceof TextView&&"消息与输入字号预览".contentEquals(((TextView)v).getText())).findFirst().get();
            assertEquals((int)(Integer)field(activity,"OUTGOING"),((android.graphics.drawable.GradientDrawable)sampleOut.getBackground()).getColor().getDefaultColor());
            assertEquals((int)(Integer)field(activity,"WALL"),((android.graphics.drawable.GradientDrawable)((View)sampleOut.getParent()).getBackground()).getColor().getDefaultColor());
            clickDialogButton("文件");press.accept("清理已接收文件");settle(service);
            android.app.Dialog confirm=org.robolectric.shadows.ShadowDialog.getLatestDialog();assertNotSame(dialog,confirm);assertTrue(confirm.isShowing());
            String body=descendants(confirm.getWindow().getDecorView()).stream().filter(v->v instanceof TextView&&!(v instanceof Button)).map(v->((TextView)v).getText().toString()).reduce("",(a,b)->a+"\n"+b);dialogScreenshot(confirm,"android-clear-received-confirm");
            clickDialogButton("清理");assertFalse(confirm.isShowing());((ExecutorService)field(service,"transferWorker")).submit(()->{}).get(5,TimeUnit.SECONDS);settle(service);
            assertFalse(exported.exists());assertFalse(internal.exists());assertNull(storage.saved(exported));assertFalse(docs.files.containsKey(android.provider.DocumentsContract.getDocumentId(saved)));assertArrayEquals(new byte[]{9},java.nio.file.Files.readAllBytes(docs.files.get(unrelated).toPath()));
            String toast=org.robolectric.shadows.ShadowToast.getTextOfLatestToast();
            assertNotNull("确认清理后没有任何结果提示",toast);assertTrue(toast,toast.contains("已清理 2 个已接收文件")&&toast.contains("2.1 KB"));
            assertTrue(body,body.contains("本机已接收的 2 个文件")&&body.contains("2.1 KB")&&body.contains("删除后文件不再保留"));assertFalse(body.contains("另存"));
            assertEquals("结果已用提示说明，不应残留含糊的“文件任务已完成”","",service.transferStatus());
            press.accept("清理已接收文件");settle(service);assertSame("没有可清理文件时不应再弹确认",confirm,org.robolectric.shadows.ShadowDialog.getLatestDialog());
            assertEquals("没有可清理的已接收文件",org.robolectric.shadows.ShadowToast.getTextOfLatestToast());
            press.accept("清理发送缓存");clickDialogButton("清理");((ExecutorService)field(service,"transferWorker")).submit(()->{}).get(5,TimeUnit.SECONDS);settle(service);
            assertFalse(staged.exists());assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast(),org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("删除 1 个暂存副本"));
            Field serviceField=MainActivity.class.getDeclaredField("service");serviceField.setAccessible(true);serviceField.set(activity,null);
            press.accept("清理已接收文件");assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast(),org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("连接服务尚未就绪"));
            serviceField.set(activity,service);
        } finally {if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void dialogSelectionOutsideAndMenuThemesRemainUsable() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(sc.get(),ChatService.class),sc.get().onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup();MainActivity activity=ac.get();android.app.Dialog dialog=null;
        try {
            for(boolean dark:new boolean[]{false,true}) {
                activity.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",dark).putString("accent","purple").apply();
                invoke(activity,"open",String.class,"");measure((View)field(activity,"root"),786,1704,true);
                invoke(activity,"showMenu",View.class,(View)field(activity,"root"));dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
                ScrollView scroller=findScroller(dialog.getWindow().getDecorView());measure(scroller,786,1200,false);
                for(View v:descendants(scroller)) if(v instanceof Button) { Button b=(Button)v;assertNotNull(b.getCompoundDrawables()[0]);assertTrue(b.getHeight()>=104); }
                snapshotView(scroller,"android-menu-"+(dark?"dark":"light"));dialog.dismiss();
            }
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            ScrollView scroller=findScroller(dialog.getWindow().getDecorView());measure(scroller,786,1200,false);
            EditText field=(EditText)descendants(scroller).stream().filter(v->v instanceof EditText).findFirst().get();field.requestFocus();field.setSelection(0,1);
            SelectionMode mode=new SelectionMode(field,field.getCustomSelectionActionModeCallback());
            android.app.Dialog current=dialog;View caption=descendants(dialog.getWindow().getDecorView()).stream().filter(v->"设置".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get();
            int[] captionPoint=new int[2],origin=new int[2];caption.getLocationOnScreen(captionPoint);dialog.getWindow().getDecorView().getLocationOnScreen(origin);
            tap(e->{e.offsetLocation(-origin[0],-origin[1]);current.dispatchTouchEvent(e);},captionPoint[0]+4,captionPoint[1]+4);assertEquals(1,mode.finishes);
            assertTrue(dialog.isShowing());
        } finally { if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy(); }
    }
    @Test public void connectionIntentMigrationDisconnectAndForegroundRestore() throws Exception {
        android.app.Application context=RuntimeEnvironment.getApplication();SharedPreferences prefs=context.getSharedPreferences("settings",0);prefs.edit().clear().commit();
        assertFalse(ChatService.shouldRestoreConnection(context));prefs.edit().putString("login","old-install").commit();assertTrue(ChatService.shouldRestoreConnection(context));
        prefs.edit().putBoolean("auto_connect",false).commit();assertFalse(ChatService.shouldRestoreConnection(context));prefs.edit().putBoolean("auto_connect",true).commit();
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();ActivityController<MainActivity> ac=null;
        try {
            shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
            while(shadowOf(context).getNextStartedService()!=null) { }
            ac=Robolectric.buildActivity(MainActivity.class).setup();settle(service);
            assertEquals(1,restoreStarts(context));
            ac.pause().stop().start().resume();settle(service);assertEquals("同一页面恢复不应重复启动",0,restoreStarts(context));
            service.disconnect();settle(service);assertFalse(ChatService.shouldRestoreConnection(context));
            ac.pause().stop().destroy();ac=null;
            ac=Robolectric.buildActivity(MainActivity.class).setup();settle(service);assertEquals("主动断开后不可自动连接",0,restoreStarts(context));
        } finally { if(ac!=null)ac.pause().stop().destroy();sc.destroy(); }
        assertFalse(ChatService.shouldRestoreConnection(context));
    }
    @Test public void upgradedInstallRestoresOnlyAfterActivityResumes() throws Exception {
        android.app.Application context=RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings",0).edit().putString("login","upgraded-install").putBoolean("auto_connect",true).putBoolean("connection_enabled",true).commit();
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();ActivityController<MainActivity> ac=null;
        try {
            shadowOf(context).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
            while(shadowOf(context).getNextStartedService()!=null) { }
            ac=Robolectric.buildActivity(MainActivity.class).create().start();settle(service);
            assertEquals("安装器返回、尚未恢复到前台时不能启动前台服务",0,restoreStarts(context));
            ac.resume();settle(service);assertEquals(1,restoreStarts(context));
            ac.pause().resume();settle(service);assertEquals("成功请求后不能重复启动",0,restoreStarts(context));
        } finally {if(ac!=null)ac.pause().stop().destroy();sc.destroy();}
    }
    @Test @Config(qualifiers="w320dp-h480dp-xhdpi") public void sheetRespectsKeyboardSizedViewportAndLastActionRemainsReachable()throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();
        android.app.Dialog dialog=null;
        try {
            View root=(View)field(activity,"root");measure(root,640,960,true);
            TextView content=new TextView(activity);content.setText("文件内容与保存路径很长\n".repeat(80));content.setTextSize(28);
            java.util.concurrent.atomic.AtomicBoolean clicked=new java.util.concurrent.atomic.AtomicBoolean();
            Method sheet=MainActivity.class.getDeclaredMethod("sheet",String.class,View.class,String.class,java.util.function.Consumer.class);sheet.setAccessible(true);
            String name="超长文件名👩🏽‍💻".repeat(24)+".webp";
            dialog=(android.app.Dialog)sheet.invoke(activity,name,content,"确认操作",(java.util.function.Consumer<android.app.Dialog>)d->{clicked.set(true);d.dismiss();});
            ScrollView scroll=findScroller(dialog.getWindow().getDecorView());assertNotNull(scroll);measure(scroll,640,440,false);assertTrue("弹窗忽略了父窗口高度",scroll.getMeasuredHeight()<=440);
            TextView caption=(TextView)descendants(scroll).stream().filter(v->v instanceof TextView&&((TextView)v).getText().toString().equals(name)).findFirst().get();assertTrue(caption.getLineCount()<=2);
            Button done=(Button)descendants(scroll).stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals("确认操作")).findFirst().get();
            scroll.scrollTo(0,scroll.getChildAt(0).getHeight());int y=done.getTop();View parent=(View)done.getParent();while(parent!=scroll){y+=parent.getTop()-parent.getScrollY();parent=(View)parent.getParent();}y-=scroll.getScrollY();
            assertTrue("最终操作按钮不能滚进视口",y>=0&&y+done.getHeight()<=scroll.getHeight());snapshotView(scroll,"android-layout-small-sheet-bottom");done.performClick();assertTrue(clicked.get());
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();scroll=findScroller(dialog.getWindow().getDecorView());
            for(View view:descendants(scroll))if(view instanceof TextView)((TextView)view).setTextSize(28);
            measure(scroll,640,600,false);
            for(View view:descendants(scroll))if(view instanceof EditText)System.out.println("28sp 初始布局："+view.getContentDescription()+" 可见="+view.isShown()+" 高度="+view.getMeasuredHeight());
            View decor=dialog.getWindow().getDecorView();java.util.Set<View> checked=new java.util.HashSet<>();
            for(int page=0;page<4;page++){
                decor.findViewWithTag("settings-tab:"+page).performClick();measure(scroll,640,600,false);
                View panel=decor.findViewWithTag("settings-page:"+page);assertTrue(panel.isShown());
                for(View view:descendants(panel))if(view instanceof EditText&&view.isShown()){
                    EditText input=(EditText)view;int required=input.getLineHeight()+input.getCompoundPaddingTop()+input.getCompoundPaddingBottom();
                    assertTrue(input.getContentDescription()+" 大字号输入被固定高度裁剪："+input.getMeasuredHeight()+" < "+required,input.getMeasuredHeight()>=required);checked.add(input);
                }
            }
            for(View view:descendants(scroll))if(view instanceof EditText)assertTrue("未实际测量："+view.getContentDescription(),checked.contains(view));
            decor.findViewWithTag("settings-tab:0").performClick();measure(scroll,640,600,false);
            snapshotView(scroll,"android-layout-settings-large-font");
        }finally{if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void nightThemeAndOutgoingScroll() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();settle(service);
        service.remove(activity);Field serviceField=MainActivity.class.getDeclaredField("service");serviceField.setAccessible(true);serviceField.set(activity,null);
        try {
            activity.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",true).putString("accent","purple").apply();
            invoke(activity,"open",String.class,"test-scroll");assertEquals(0xff211b2e,field(activity,"SURFACE"));assertEquals(0xff9a78e6,field(activity,"BLUE"));
            java.util.List<LanNode.Message> rows=new ArrayList<>();for(int i=0;i<40;i++){LanNode.Message m=new LanNode.Message();m.number=i;m.time=1;m.text="长列表消息 "+i;m.state="已收到";rows.add(m);}
            Method render=MainActivity.class.getDeclaredMethod("renderMessages",java.util.List.class);render.setAccessible(true);render.invoke(activity,rows);screenshot(activity,"android-night");shadowOf(Looper.getMainLooper()).idle();
            ScrollView scroll=(ScrollView)field(activity,"scroll");scroll.scrollTo(0,0);
            LanNode.Message outgoing=new LanNode.Message();outgoing.number=100;outgoing.time=2;outgoing.outgoing=true;outgoing.text="发送后到最新";outgoing.state="等待确认";rows.add(outgoing);render.invoke(activity,rows);screenshot(activity,"android-outgoing-scroll");shadowOf(Looper.getMainLooper()).idle();
            assertTrue(scroll.getScrollY()>0);assertTrue(scroll.getScrollY()+scroll.getHeight()>=scroll.getChildAt(0).getHeight());
            scroll.scrollTo(0,0);outgoing.state="已送达";render.invoke(activity,rows);shadowOf(Looper.getMainLooper()).idle();assertEquals(0,scroll.getScrollY());
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();dialogScreenshot(dialog,"android-night-settings");dialog.dismiss();
        }finally{ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void darkPreviewScreenshots() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        service.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",true).putString("accent","purple").apply();
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();
        try {
            settle(service);
            LanNode.Peer a=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"test-windows","Windows","设计讨论","界面测试");
            LanNode.Peer b=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32426"),"test-android","Android","开发联调","界面测试");
            ExecutorService io=(ExecutorService)field(service,"io"); ChatStore store=(ChatStore)field(service,"store");
            io.submit(()->{
                LanNode.Message incoming=new LanNode.Message(); incoming.number=1; incoming.time=1791285000000L; incoming.text="深色主题下气泡与对比度也很清晰。\n晚上传输文件不刺眼。"; incoming.state="已收到"; store.message(a,incoming,false,false);
                LanNode.Message outgoing=new LanNode.Message(); outgoing.number=2; outgoing.time=incoming.time+60000; outgoing.outgoing=true; outgoing.text="暮紫夜间配色与桌面端保持同步。"; outgoing.state="已送达"; store.message(a,outgoing,false,true);
                LanNode.Message file=new LanNode.Message(); file.number=3; file.time=outgoing.time+60000; file.text="夜间模式预览资料。"; file.state="已收到"; file.files=Collections.singletonList(new Protocol.Attachment(0,"界面说明.pdf",24000,0)); store.message(a,file,false,false);
                LanNode.Message second=new LanNode.Message(); second.number=4; second.time=incoming.time-60000; second.text="手机热点与 Wi-Fi 均可直接发现。"; second.state="已收到"; store.message(b,second,false,false);
            }).get(5,TimeUnit.SECONDS);
            service.active(a.id()); settle(service); service.active(""); settle(service);
            assertEquals(2,service.conversations().size());
            screenshot(activity,"android-conversations-dark");
            invoke(activity,"open",String.class,a.id()); settle(service);
            screenshot(activity,"android-chat-dark");
        } finally { ac.pause().stop().destroy(); sc.destroy(); }
    }
    @Test public void appearancePresetsFontAndWallpaperPersistFromSettingsUi() throws Exception {
        ServiceController<ChatService> serviceController=Robolectric.buildService(ChatService.class).create();ChatService service=serviceController.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> controller=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=controller.get();
        try {
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();ScrollView scroller=findScroller(dialog.getWindow().getDecorView());clickDialogButton("外观");measure(scroller,786,1500,false);
            java.util.List<View> controls=descendants(scroller);Button mint=(Button)controls.stream().filter(v->v instanceof Button&&((Button)v).getText().toString().startsWith("薄荷")).findFirst().get();mint.performClick();
            SeekBar size=(SeekBar)controls.stream().filter(v->v instanceof SeekBar).findFirst().get();size.setProgress(8);
            TextView sample=(TextView)controls.stream().filter(v->v instanceof TextView&&((TextView)v).getText().toString().equals("消息与输入字号预览")).findFirst().get();assertEquals(22*activity.getResources().getDisplayMetrics().scaledDensity,sample.getTextSize(),.1f);
            measure(scroller,786,1500,false);Button jump=(Button)descendants(dialog.getWindow().getDecorView()).stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals("外观")).findFirst().get();jump.performClick();snapshotView(scroller,"android-appearance-settings");dialogScreenshot(dialog,"android-settings-fixed-footer");
            Button save=(Button)descendants(dialog.getWindow().getDecorView()).stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals("保存")).findFirst().get();save.performClick();SharedPreferences prefs=activity.getSharedPreferences("settings",0);assertEquals(22,prefs.getInt("chat_font_size",0));assertEquals("green",prefs.getString("accent",""));assertEquals("lines",prefs.getString("chat_background",""));assertFalse(prefs.getBoolean("dark_mode",true));
            invoke(activity,"open",String.class,"appearance-test");assertEquals(22*activity.getResources().getDisplayMetrics().scaledDensity,((EditText)field(activity,"editor")).getTextSize(),.1f);assertTrue(((View)field(activity,"body")).getBackground() instanceof ChatWallpaper);
            Bitmap original=Bitmap.createBitmap(64,32,Bitmap.Config.ARGB_8888);File image=new File(activity.getFilesDir(),"wallpaper-test.png");try(OutputStream stream=new FileOutputStream(image)){original.compress(Bitmap.CompressFormat.PNG,100,stream);}original.recycle();Bitmap loaded=ChatWallpaper.load(activity,android.net.Uri.fromFile(image));assertEquals(64,loaded.getWidth());loaded.recycle();assertTrue(image.delete());
        }finally{controller.pause().stop().destroy();serviceController.destroy();}
    }
    @Test public void settingsControlsHaveGapsAtNormalAndNarrowWidths() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();
        try {
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();ScrollView scroll=findScroller(dialog.getWindow().getDecorView());
            for(String tab:new String[]{"外观","文件","诊断"})for(int width:new int[]{786,640}){
                clickDialogButton(tab);
                measure(scroll,width,1400,false);
                for(View view:descendants(scroll))if(view.isShown()&&view instanceof RadioGroup){RadioGroup group=(RadioGroup)view;for(int i=1;i<group.getChildCount();i++){View previous=group.getChildAt(i-1),next=group.getChildAt(i);int gap=next.getTop()==previous.getTop()?next.getLeft()-previous.getRight():next.getTop()-previous.getBottom();assertTrue("选项按钮贴在一起",gap>=16);}}
                java.util.List<View> views=descendants(scroll);for(View view:views)if(view.isShown()&&view instanceof Button){ViewGroup parent=(ViewGroup)view.getParent();int index=parent.indexOfChild(view);if(index>0&&parent instanceof LinearLayout&&!(parent instanceof RadioGroup)&&((LinearLayout)parent).getOrientation()==LinearLayout.VERTICAL&&parent.getChildAt(index-1) instanceof Button){
                    View previous=parent.getChildAt(index-1);
                    if(view instanceof CompoundButton||previous instanceof CompoundButton)assertTrue("开关行重叠",view.getTop()>=previous.getBottom());
                    else assertTrue("纵向按钮没有间距",view.getTop()-previous.getBottom()>=16);
                }}
            }
            measure(scroll,640,1000,false);clickDialogButton("外观");snapshotView(scroll,"android-settings-spacing-narrow");
            measure(scroll,786,1400,false);clickDialogButton("外观");snapshotView(scroll,"android-settings-spacing-appearance");dialogScreenshot(dialog,"android-settings-spacing-fixed");clickDialogButton("诊断");snapshotView(scroll,"android-settings-spacing-diagnostics");dialogScreenshot(dialog,"android-settings-spacing-diagnostics-full");dialog.dismiss();
        }finally{ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void aboutDialogLinksToGithubRepository() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup();MainActivity activity=ac.get();android.app.Dialog dialog=null;
        try {
            Method showAbout=MainActivity.class.getDeclaredMethod("showAbout");showAbout.setAccessible(true);showAbout.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            View about=descendants(dialog.getWindow().getDecorView()).stream().filter(v->"GitHub 仓库：github.com/noway1467/fq".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get();
            assertTrue(about.isFocusable());dialogScreenshot(dialog,"android-about-light");
            about.performClick();Intent intent=shadowOf(activity).getNextStartedActivity();assertNotNull(intent);assertEquals(Intent.ACTION_VIEW,intent.getAction());assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE));assertEquals("https://github.com/noway1467/fq",intent.getDataString());
            dialog.dismiss();activity.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",true).commit();Method theme=MainActivity.class.getDeclaredMethod("applyTheme");theme.setAccessible(true);theme.invoke(activity);showAbout.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();dialogScreenshot(dialog,"android-about-dark");measure(dialog.getWindow().getDecorView(),640,600,true);snapshotView(dialog.getWindow().getDecorView(),"android-about-compact");
        } finally {if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void settingsColorSelectionPersistsWithoutSpinner()throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();android.app.Dialog dialog=null;
        try {
            MainActivity activity=ac.get();Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            clickDialogButton("外观");
            java.util.List<View> views=descendants(dialog.getWindow().getDecorView());assertFalse(views.stream().anyMatch(v->v instanceof Spinner));
            RadioGroup colors=(RadioGroup)views.stream().filter(v->v instanceof RadioGroup).findFirst().get();assertNotEquals(-1,colors.getCheckedRadioButtonId());
            RadioButton purple=(RadioButton)views.stream().filter(v->v instanceof RadioButton&&"purple".equals(v.getTag())).findFirst().get();purple.performClick();assertEquals(purple.getId(),colors.getCheckedRadioButtonId());
            for(View view:views)view.jumpDrawablesToCurrentState();dialogScreenshot(dialog,"android-settings-selection");
            clickDialogButton("诊断");views=descendants(dialog.getWindow().getDecorView());Switch diagnostics=(Switch)views.stream().filter(v->v instanceof Switch&&"记录故障诊断".contentEquals(((Switch)v).getText())).findFirst().get();assertFalse(diagnostics.isChecked());diagnostics.setChecked(true);
            ScrollView diagnosticScroll=(ScrollView)views.stream().filter(v->v instanceof ScrollView).findFirst().get();diagnosticScroll.fullScroll(View.FOCUS_DOWN);shadowOf(Looper.getMainLooper()).idle();dialogScreenshot(dialog,"android-diagnostics-settings");
            Button save=(Button)views.stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals("保存")).findFirst().get();save.performClick();assertEquals("purple",activity.getSharedPreferences("settings",0).getString("accent",""));
            assertTrue(activity.getSharedPreferences("settings",0).getBoolean("diagnostics",false));
            settings.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();clickDialogButton("外观");RadioGroup restored=(RadioGroup)descendants(dialog.getWindow().getDecorView()).stream().filter(v->v instanceof RadioGroup).findFirst().get();assertEquals("purple",restored.findViewById(restored.getCheckedRadioButtonId()).getTag());
        }finally{if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void unifiedThemeAndMessageActionsKeepCopyAndForward()throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();PopupWindow popup=null;
        try {
            MainActivity activity=ac.get();Method apply=MainActivity.class.getDeclaredMethod("applyTheme");apply.setAccessible(true);
            Method blend=MainActivity.class.getDeclaredMethod("blend",int.class,int.class,float.class);blend.setAccessible(true);
            // 十二套配色与 Windows Theme.Configure 同值：逐套核对强调色与表面色，选中底与发出气泡按 Windows Sky / Outgoing 公式换算。
            Map<String,int[]> windows=new HashMap<>();windows.put("blue-false",new int[]{0xff3390ec,0xffffffff});windows.put("blue-true",new int[]{0xff3390ec,0xff17212b});windows.put("green-false",new int[]{0xff229974,0xfff7fbf8});
            windows.put("green-true",new int[]{0xff2cb385,0xff14221d});windows.put("purple-false",new int[]{0xff8b67d7,0xfffcf9fd});windows.put("purple-true",new int[]{0xff9a78e6,0xff211b2e});
            windows.put("amber-false",new int[]{0xffd97706,0xfffffdf9});windows.put("amber-true",new int[]{0xffdd8014,0xff221b15});windows.put("rose-false",new int[]{0xffe0537c,0xfffff9fb});
            windows.put("rose-true",new int[]{0xffe25b84,0xff24181e});windows.put("slate-false",new int[]{0xff4b647d,0xfffafbfd});windows.put("slate-true",new int[]{0xff5f7e9e,0xff181c21});
            for(boolean dark:new boolean[]{false,true})for(String accent:new String[]{"blue","green","purple","amber","rose","slate"}){
                activity.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",dark).putString("accent",accent).apply();apply.invoke(activity);
                assertEquals(windows.get(accent+"-"+dark)[0],field(activity,"BLUE"));assertEquals(windows.get(accent+"-"+dark)[1],field(activity,"SURFACE"));
                assertEquals(blend.invoke(null,(Integer)field(activity,"BLUE"),(Integer)field(activity,"SURFACE"),dark?.30f:.17f),field(activity,"BUBBLE"));
                assertEquals(blend.invoke(null,(Integer)field(activity,"BLUE"),(Integer)field(activity,dark?"LINE":"SURFACE"),dark?.29f:.15f),field(activity,"OUTGOING"));
            }
            activity.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",false).putString("accent","blue").apply();apply.invoke(activity);
            LanNode.Message message=new LanNode.Message();message.text="原文 😊\n不要改写";LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"ui","host","来源","测试");
            Method actions=MainActivity.class.getDeclaredMethod("messageActions",LanNode.Message.class,LanNode.Peer.class);actions.setAccessible(true);actions.invoke(activity,message,peer);popup=(PopupWindow)field(activity,"messageActionPopup");
            java.util.List<View> views=descendants(popup.getContentView());assertTrue(views.stream().anyMatch(v->v instanceof Button&&((Button)v).getText().toString().equals("转发")));
            measure(popup.getContentView(),popup.getWidth(),popup.getHeight(),true);snapshotView(popup.getContentView(),"android-unified-message-actions");Button copy=(Button)views.stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals("复制")).findFirst().get();copy.performClick();
            assertEquals(message.text,activity.getSystemService(ClipboardManager.class).getPrimaryClip().getItemAt(0).getText().toString());assertFalse(popup.isShowing());
        }finally{if(popup!=null)popup.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void expandedThemesWallpapersAndSmoothProfileSave() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();android.app.Dialog dialog=null;
        try {
            MainActivity activity=ac.get();
            for(String pattern:new String[]{"grid","aurora"}){
                ChatWallpaper wallpaper=new ChatWallpaper(activity,new int[]{0xffd6e9fa,0xffc6d6f6,0xffcbe5ee,0xffdbd6f5},0xffcfdff3,0xff3390ec,false,pattern,null);
                wallpaper.setBounds(0,0,180,120);Bitmap rendered=Bitmap.createBitmap(180,120,Bitmap.Config.ARGB_8888);wallpaper.draw(new android.graphics.Canvas(rendered));
                java.util.Set<Integer> colors=new java.util.HashSet<>();for(int y=0;y<120;y+=6)for(int x=0;x<180;x+=6)colors.add(rendered.getPixel(x,y));
                assertTrue("Android 新增壁纸图案未绘制纹理："+pattern,colors.size()>4);rendered.recycle();
            }
            invoke(activity,"open",String.class,"smooth-save-peer");
            EditText editor=(EditText)field(activity,"editor");editor.setText("未发送草稿");
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
            java.util.List<View> views=descendants(dialog.getWindow().getDecorView());
            EditText nickname=(EditText)views.stream().filter(v->v instanceof EditText&&"昵称".contentEquals(v.getContentDescription())).findFirst().get();
            nickname.setText("本地改名不重绘");
            Button save=(Button)views.stream().filter(v->v instanceof Button&&"保存".equals(((Button)v).getText().toString())).findFirst().get();save.performClick();
            assertSame("仅修改资料不应销毁并重建输入框实例",editor,field(activity,"editor"));
            assertEquals("未发送草稿",((EditText)field(activity,"editor")).getText().toString());
        }finally{if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void savingAvatarOrNicknameOnConversationListDoesNotDuplicateList() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();android.app.Dialog dialog=null,picker=null;
        try {
            MainActivity activity=ac.get();settle(service);
            ChatStore.Conversation row=new ChatStore.Conversation();row.peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"dupcheck","host","列表不重复","");row.peer.online=true;row.preview="初始预览";
            Field conversations=ChatService.class.getDeclaredField("conversations");conversations.setAccessible(true);conversations.set(service,Arrays.asList(row));
            invoke(activity,"open",String.class,"");settle(service);
            ViewGroup body=(ViewGroup)field(activity,"body");int initialChildren=body.getChildCount();assertEquals(4,initialChildren);
            ListView initialList=(ListView)field(activity,"list");assertNotNull(initialList);
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);
            for(int i=0;i<3;i++) {
                settings.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
                java.util.List<View> views=descendants(dialog.getWindow().getDecorView());
                if(i==0) {
                    views.stream().filter(v->v instanceof TextView&&v.isClickable()&&"更换头像".equals(((TextView)v).getText().toString())).findFirst().get().performClick();
                    picker=org.robolectric.shadows.ShadowDialog.getLatestDialog();
                    java.util.List<View> pickerViews=descendants(picker.getWindow().getDecorView());
                    pickerViews.stream().filter(v->"内置头像：熬夜猫头鹰".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get().performClick();
                    pickerViews.stream().filter(v->v instanceof Button&&"使用此头像".equals(((Button)v).getText().toString())).findFirst().get().performClick();
                    picker=null;
                }
                EditText nickname=(EditText)views.stream().filter(v->v instanceof EditText&&"昵称".contentEquals(v.getContentDescription())).findFirst().get();
                nickname.setText("主列表改名"+i);
                Button save=(Button)views.stream().filter(v->v instanceof Button&&"保存".equals(((Button)v).getText().toString())).findFirst().get();save.performClick();
                settle(service);
                assertEquals("",field(activity,"selected"));
                assertEquals("保存资料不应向主体容器重复堆叠列表",initialChildren,body.getChildCount());
                assertSame("保存头像/昵称后不应重建并叠加列表视图",initialList,field(activity,"list"));
                assertEquals("会话列表不应重复创建",1L,descendants(body).stream().filter(v->v instanceof ListView&&((ListView)v).getAdapter() instanceof ConversationAdapter).count());
                assertEquals("全局历史搜索列表不应重复创建",1L,descendants(body).stream().filter(v->"全局聊天记录搜索".equals(v.getContentDescription())).count());
            }
            assertEquals("builtin:15",activity.getSharedPreferences("settings",0).getString("avatar",""));
            assertEquals("主列表改名2",activity.getSharedPreferences("settings",0).getString("name",""));
        }finally{if(picker!=null)picker.dismiss();if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void darkThemeAndSystemNightSyncStatusAndNavigationBars() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();android.app.Dialog dialog=null;
        String qualifiers=RuntimeEnvironment.getQualifiers();
        try {
            MainActivity activity=ac.get();
            int lightMask=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            int legacyMask=View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            WindowInsetsController controller=activity.getWindow().getInsetsController();
            assertNotNull(controller);
            assertEquals(0xffffffff,((android.graphics.drawable.ColorDrawable)activity.getWindow().getDecorView().getBackground()).getColor());
            assertEquals(lightMask,controller.getSystemBarsAppearance()&lightMask);
            if(android.os.Build.VERSION.SDK_INT<35)assertEquals(0xffffffff,activity.getWindow().getStatusBarColor());
            Method render=MainActivity.class.getDeclaredMethod("renderPage");render.setAccessible(true);
            for(String accent:new String[]{"blue","green","purple","amber","rose","slate"}) {
                activity.getSharedPreferences("settings",Context.MODE_PRIVATE).edit().putBoolean("follow_system_theme",false).putBoolean("dark_mode",true).putString("accent",accent).commit();
                render.invoke(activity);
                int surface=(Integer)field(activity,"SURFACE");
                if(android.os.Build.VERSION.SDK_INT<35){
                    assertEquals("深色主题状态栏颜色未跟随主题表面色："+accent,surface,activity.getWindow().getStatusBarColor());
                    assertEquals("深色主题导航栏颜色未跟随主题表面色："+accent,surface,activity.getWindow().getNavigationBarColor());
                }
                assertEquals("深色主题未清除浅色系统栏图标标记："+accent,0,activity.getWindow().getInsetsController().getSystemBarsAppearance()&lightMask);
                assertEquals("深色主题未清除旧版浅色系统栏标记："+accent,0,activity.getWindow().getDecorView().getSystemUiVisibility()&legacyMask);
                assertTrue(activity.getWindow().getDecorView().getBackground() instanceof android.graphics.drawable.ColorDrawable);
                assertEquals(surface,((android.graphics.drawable.ColorDrawable)activity.getWindow().getDecorView().getBackground()).getColor());
                assertEquals(surface,((android.graphics.drawable.ColorDrawable)((View)field(activity,"root")).getBackground()).getColor());
            }
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);
            dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();assertNotNull(dialog);
            assertEquals("深色主题设置弹窗未清除浅色状态栏图标标记",0,dialog.getWindow().getInsetsController().getSystemBarsAppearance()&lightMask);
            dialog.dismiss();dialog=null;
            activity.getSharedPreferences("settings",Context.MODE_PRIVATE).edit().putBoolean("follow_system_theme",true).putBoolean("dark_mode",false).putString("accent","blue").commit();
            RuntimeEnvironment.setQualifiers("+night");
            android.content.res.Configuration nightConfig=new android.content.res.Configuration(activity.getResources().getConfiguration());
            nightConfig.uiMode=(nightConfig.uiMode&~android.content.res.Configuration.UI_MODE_NIGHT_MASK)|android.content.res.Configuration.UI_MODE_NIGHT_YES;
            activity.getResources().updateConfiguration(nightConfig,activity.getResources().getDisplayMetrics());
            activity.onConfigurationChanged(nightConfig);
            assertTrue((Boolean)field(activity,"DARK"));
            assertEquals(0xff17212b,((android.graphics.drawable.ColorDrawable)activity.getWindow().getDecorView().getBackground()).getColor());
            assertEquals(0,activity.getWindow().getInsetsController().getSystemBarsAppearance()&lightMask);
        }finally{RuntimeEnvironment.setQualifiers(qualifiers);if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void legacySystemBarsClearAndSetLightFlagsAcrossApiLevels() {
        int light26=View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        int light27=View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        assertEquals(light26,SystemBars.legacySystemUiVisibility(0,false,26)&light27);
        assertEquals(light27,SystemBars.legacySystemUiVisibility(0,false,28)&light27);
        assertEquals(0,SystemBars.legacySystemUiVisibility(light27,true,26)&light27);
        assertEquals(0,SystemBars.legacySystemUiVisibility(light27,true,28)&light27);
        assertEquals(0xff17212b,SystemBars.navigationBarColor(false,0xffffffff,26));
        assertEquals(0xffffffff,SystemBars.navigationBarColor(false,0xffffffff,27));
        assertEquals(0xff17212b,SystemBars.navigationBarColor(true,0xff17212b,26));
    }

    @Test @Config(qualifiers="w320dp-h640dp-xhdpi")
    public void languageSettingPersistsRerendersEnglishWithoutOverflowAndRestoresChinese() throws Exception {
        assertEquals(I18n.ZH, I18n.normalize(null));
        assertEquals(I18n.ZH, I18n.normalize("invalid"));
        assertEquals(I18n.EN, I18n.normalize("EN"));
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", 0).edit()
                .putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false)
                .putString(I18n.KEY, "invalid-value")
                .commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(service, ChatService.class), service.onBind(new Intent()));
        Dialog dialog = null;
        try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = ac.get();
            settle(service);
            assertEquals(I18n.ZH, I18n.language());
            assertEquals("0 人在线", ((TextView) field(activity, "subtitle")).getText().toString());

            Method openSettings = MainActivity.class.getDeclaredMethod("settings");
            openSettings.setAccessible(true);
            openSettings.invoke(activity);
            dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog();
            View decor = dialog.getWindow().getDecorView();
            View enBtn = decor.findViewWithTag("language-en");
            assertNotNull("通用设置缺少 English 选项", enBtn);
            enBtn.performClick();
            clickDialogButton("保存");
            dialog = null;
            shadowOf(Looper.getMainLooper()).idle();

            assertEquals(I18n.EN, context.getSharedPreferences("settings", 0).getString(I18n.KEY, ""));
            assertEquals(I18n.EN, I18n.language());
            assertEquals("Receive files & text", I18n.dynamic("接收文件与文本互传"));
            assertEquals("Receive files & text  ·  Port 54321", I18n.dynamic("接收文件与文本互传  ·  端口 54321"));
            assertEquals("report.pdf (3 files)", I18n.dynamic("report.pdf 等 3 个文件"));
            assertEquals("report.pdf (3 files)  ·  Port 54321", I18n.dynamic("report.pdf 等 3 个文件  ·  端口 54321"));
            assertEquals("Share File", I18n.t("分享文件"));
            assertEquals("Shared Files", I18n.t("已分享文件"));
            assertEquals("Copied File location", I18n.tf("已复制{0}", I18n.t("文件位置")));
            assertEquals("59 min left", I18n.dynamic("剩余 59 分钟"));
            assertEquals("~2 hr 15 min left", I18n.dynamic("剩余约 2 小时 15 分钟"));
            assertEquals("2d 3 hr left", I18n.dynamic("剩余 2 天 3 小时"));
            assertEquals("剩余 -1 分钟", I18n.dynamic("剩余 -1 分钟"));
            for (String raw : new String[]{"A 等 个文件", "剩余 1 天 小时", "剩余 1 小时 分钟"}) {
                assertEquals(raw, I18n.dynamic(raw));
            }
            assertEquals(
                    "Check failed (Update checks are rate-limited. Try again later.)",
                    I18n.dynamic("检查失败（检查更新过于频繁，请稍后重试）"));
            Bitmap refreshBmp = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888);
            try {
                MenuIcon retryIcon = new MenuIcon(activity, "只重试当前列表中的失败项", Color.BLACK);
                retryIcon.setBounds(0, 0, 24, 24);
                retryIcon.draw(new Canvas(refreshBmp));
                assertEquals("刷新箭头不应画在旧歪斜位置 (15,3)", 0, Color.alpha(refreshBmp.getPixel(15, 3)));
                assertTrue("刷新箭头末端应位于右下切线区", Color.alpha(refreshBmp.getPixel(19, 8)) > 0);
            } finally {
                refreshBmp.recycle();
            }
            assertEquals("0 online", ((TextView) field(activity, "subtitle")).getText().toString());
            EditText search = (EditText) field(activity, "search");
            assertEquals("Search", search.getHint().toString());

            openSettings.invoke(activity);
            dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog();
            decor = dialog.getWindow().getDecorView();
            measure(decor, 640, 1280, true);
            String[] enTabs = {"General", "Theme", "Files", "Logs", "About"};
            for (int i = 0; i < enTabs.length; i++) {
                Button tab = decor.findViewWithTag("settings-tab:" + i);
                assertNotNull(tab);
                assertEquals(enTabs[i], tab.getText().toString());
                assertTrue("英文标签宽度不足: " + enTabs[i], tab.getWidth() > 0);
                assertNotNull(tab.getLayout());
                assertEquals("英文标签不应换行: " + enTabs[i], 1, tab.getLayout().getLineCount());
                assertEquals("英文标签不应截断: " + enTabs[i], 0, tab.getLayout().getEllipsisCount(0));
            }
            View zhBtn = decor.findViewWithTag("language-zh");
            assertNotNull(zhBtn);
            zhBtn.performClick();
            clickDialogButton("Save");
            dialog = null;
            shadowOf(Looper.getMainLooper()).idle();

            assertEquals(I18n.ZH, context.getSharedPreferences("settings", 0).getString(I18n.KEY, ""));
            assertEquals(I18n.ZH, I18n.language());
            assertEquals("0 人在线", ((TextView) field(activity, "subtitle")).getText().toString());
        } finally {
            I18n.setLanguage(I18n.ZH);
            if (dialog != null) dialog.dismiss();
            sc.destroy();
        }
    }
}
