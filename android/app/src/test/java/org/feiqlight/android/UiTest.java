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

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35, qualifiers="w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class UiTest {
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
                assertEquals(labels.indexOf("设置")+1,labels.indexOf("关于"));assertEquals(labels.indexOf("关于")+1,labels.indexOf("检查更新"));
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
                snapshotView(decor,"android-add-contact-"+(dark?"dark":"light"));dialog.dismiss();
            }finally{service.node=null;sc.destroy();}
        }
    }
    @Test public void collaborationReplyBrowserAndGlobalSearchKeepDraftAndReuseRows()throws Exception {
        for(boolean dark:new boolean[]{false,true}){
            RuntimeEnvironment.getApplication().getSharedPreferences("settings",0).edit().putBoolean("follow_system_theme",false).putBoolean("dark_mode",dark).putBoolean("auto_connect",false).commit();
            ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
            shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
            try(ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity=ac.get();settle(service);
                LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"collaboration"+dark,"host","协作 中文 English","");
                LanNode.Message original=new LanNode.Message();original.number=19;original.time=1;original.text="原消息 中文 English（https://example.com/a(b)）";original.state="已收到";
                original.files.add(new Protocol.Attachment(0,"photo.jpg",42,1));
                LanNode.Message reply=new LanNode.Message();reply.number=20;reply.time=2;reply.text="引用回复正文";reply.state="已收到";reply.replyPacket=19;reply.replyPreview="原消息摘要";reply.replySender="联系人";
                service.io.submit(()->{service.store.message(peer,original,false,false);service.store.message(peer,reply,false,false);service.publish();}).get();settle(service);
                invoke(activity,"open",String.class,peer.id());settle(service);EditText editor=(EditText)field(activity,"editor");editor.setText("保留草稿 😀\nEnglish\n第三行\n第四行\n第五行");
                service.setReply(peer.id(),original);settle(service);screenshot(activity,"android-collaboration-"+(dark?"dark":"light"));
                int thirdLineBottom=editor.getLayout().getLineBottom(2),padding=editor.getCompoundPaddingTop()+editor.getCompoundPaddingBottom();
                assertTrue("Emoji 字体使第三行被截断",editor.getHeight()-padding>=thirdLineBottom);
                assertTrue("输入区超过三行实际高度",editor.getHeight()<=thirdLineBottom+padding);assertTrue(editor.getText().toString().endsWith("第五行"));
                assertTrue(editor.getText().toString().startsWith("保留草稿"));assertEquals(View.VISIBLE,((View)field(activity,"replyBar")).getVisibility());
                ChatStore.Conversation contact=service.conversations().stream().filter(c->c.peer.id().equals(peer.id())).findFirst().get();
                ConversationBrowser browser=new ConversationBrowser(activity,contact,message->{});browser.show();settle(service);View decor=browser.getWindow().getDecorView();measure(decor,786,1440,true);
                assertEquals(1,((GridView)descendants(decor).stream().filter(v->v instanceof GridView).findFirst().get()).getCount());snapshotView(decor,"android-categories-"+(dark?"dark":"light"));
                Button mediaTab=(Button)descendants(decor).stream().filter(v->v instanceof Button&&"图片/视频".contentEquals(((Button)v).getText())).findFirst().get();
                LinearLayout tabRow=(LinearLayout)mediaTab.getParent();
                for(int i=1;i<tabRow.getChildCount();i++)assertTrue("分类按钮没有8dp间隔",tabRow.getChildAt(i).getLeft()-tabRow.getChildAt(i-1).getRight()>=activity.dp(8));
                Button back=(Button)descendants(decor).stream().filter(v->v instanceof Button&&"上一页".contentEquals(((Button)v).getText())).findFirst().get();LinearLayout footer=(LinearLayout)back.getParent();
                for(int i=1;i<footer.getChildCount();i++)assertTrue("底部按钮没有8dp间隔",footer.getChildAt(i).getLeft()-footer.getChildAt(i-1).getRight()>=activity.dp(8));
                measure(decor,640,960,true);snapshotView(decor,"android-categories-compact-"+(dark?"dark":"light"));
                assertTrue("窄屏分类标题被截断",mediaTab.getPaint().measureText(mediaTab.getText().toString())<=mediaTab.getWidth()-mediaTab.getCompoundPaddingLeft()-mediaTab.getCompoundPaddingRight());
                Button files=(Button)descendants(decor).stream().filter(v->v instanceof Button&&"文件".contentEquals(((Button)v).getText())).findFirst().get();files.performClick();settle(service);
                assertEquals(1,((ListView)descendants(decor).stream().filter(v->v instanceof ListView).findFirst().get()).getCount());browser.dismiss();assertTrue(editor.getText().toString().startsWith("保留草稿"));
                activity.showHistory(contact,"");settle(service);Dialog history=(Dialog)field(activity,"historyDialog");
                View historyRoot=history.getWindow().getDecorView();measure(historyRoot,786,1568,true);
                View mediaFilter=descendants(historyRoot).stream().filter(v->"图片 / 视频".equals(v.getContentDescription())).findFirst().get();mediaFilter.performClick();settle(service);
                GridView mediaGrid=(GridView)descendants(historyRoot).stream().filter(v->v instanceof GridView).findFirst().get();assertEquals(1,mediaGrid.getCount());assertTrue(mediaGrid.isShown());
                snapshotView(historyRoot,"android-history-integrated-"+(dark?"dark":"light"));
                EditText historySearch=(EditText)descendants(historyRoot).stream().filter(v->"搜索聊天记录".equals(v.getContentDescription())).findFirst().get();historySearch.setText("不存在 empty");assertEquals("输入变化后旧分类仍可点击",0,mediaGrid.getCount());settle(service);assertEquals(0,mediaGrid.getCount());
                historySearch.setText("");descendants(historyRoot).stream().filter(v->"全部记录".equals(v.getContentDescription())).findFirst().get().performClick();settle(service);assertFalse(mediaGrid.isShown());history.dismiss();
                invoke(activity,"open",String.class,"");settle(service);activity.search.setText("English");settle(service);
                View root=(View)field(activity,"root");measure(root,786,1704,true);ListView matches=(ListView)descendants(root).stream().filter(v->"全局聊天记录搜索".equals(v.getContentDescription())).findFirst().get();assertTrue(matches.getCount()>0);
                android.widget.ListAdapter adapter=matches.getAdapter();View row=adapter.getView(0,null,matches);for(int i=0;i<100;i++)assertSame(row,adapter.getView(0,row,matches));snapshotView(root,"android-global-search-"+(dark?"dark":"light"));
                activity.search.setText("没有匹配的词");assertEquals(0,matches.getCount());settle(service);assertEquals(0,matches.getCount());
            }finally{sc.destroy();}
        }
    }
    @Test public void historyScrollReusesRowsAndPreparedHighlightWithoutStaleAttachments()throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        try(ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity=ac.get();settle(service);LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"reuse-search","host","搜索滚动","");
            ExecutorService io=(ExecutorService)field(service,"io");ChatStore store=(ChatStore)field(service,"store");
            io.submit(()->{for(int i=0;i<120;i++){LanNode.Message message=new LanNode.Message();message.number=i+1;message.time=i+1;message.state="已收到";message.text="搜索 中文 English 😊 "+i+"\n"+"长内容 ".repeat(80);if(i%2==0)message.files.add(new Protocol.Attachment(0,"附件 "+i+".txt",10,0));store.message(peer,message,false,false);}}).get();
            service.active(peer.id());settle(service);invoke(activity,"open",String.class,peer.id());settle(service);invoke(activity,"showHistory",ChatStore.Conversation.class,service.conversations().get(0));settle(service);
            android.app.Dialog dialog=(android.app.Dialog)field(activity,"historyDialog");ListView list=(ListView)descendants(dialog.getWindow().getDecorView()).stream().filter(view->view instanceof ListView).findFirst().get();
            assertEquals("聊天记录应占满宽度", ViewGroup.LayoutParams.MATCH_PARENT,
                    dialog.getWindow().getAttributes().width);
            assertEquals("聊天记录应与传输任务一样使用全高", ViewGroup.LayoutParams.MATCH_PARENT,
                    dialog.getWindow().getAttributes().height);
            assertEquals(100,list.getCount());android.widget.ListAdapter adapter=list.getAdapter();View row=adapter.getView(0,null,list);TextView body=(TextView)descendants(row).stream().filter(view->view instanceof TextView&&((TextView)view).getText().toString().contains("长内容")).findFirst().get();
            CharSequence prepared=body.getText();long start=System.nanoTime();
            for(int i=0;i<100;i++)assertSame(row,adapter.getView(0,row,list));
            assertSame("相同行绑定重复设置了正文或高亮",prepared,body.getText());
            for(int i=0;i<200;i++){int index=i%100;assertSame(row,adapter.getView(index,row,list));LanNode.Message message=(LanNode.Message)adapter.getItem(index);assertTrue(body.getText().toString().contains("😊 "+(message.number-1)));long files=descendants(row).stream().filter(view->view instanceof TextView&&view.getVisibility()==View.VISIBLE&&((TextView)view).getText().toString().startsWith("附件 ")).count();assertEquals(message.files.size(),files);}
            System.out.println("HISTORY_BIND_300_MS="+(System.nanoTime()-start)/1000000.0+" ROW_REUSED=true");
            measure(dialog.getWindow().getDecorView(),786,1440,true);list.setSelection(40);measure(dialog.getWindow().getDecorView(),786,1440,true);assertTrue(list.getFirstVisiblePosition()>0);
            EditText input=(EditText)descendants(dialog.getWindow().getDecorView()).stream().filter(view->"搜索聊天记录".equals(view.getContentDescription())).findFirst().get();
            View stale=adapter.getView(0,null,list);input.setText("无匹配");stale.performClick();assertTrue("输入变更后旧结果仍能跳转",dialog.isShowing());settle(service);assertEquals(0,list.getCount());dialog.dismiss();
        }finally{sc.destroy();}
    }
    @Test public void chatScrollReusesUnchangedBubblesAndNeverQueriesSafOnUi()throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        try(ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity=ac.get();settle(service);LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"chat-scroll","host","聊天滚动","");
            ExecutorService io=(ExecutorService)field(service,"io");ChatStore store=(ChatStore)field(service,"store");List<LanNode.Message> rows=new ArrayList<>();
            for(int i=0;i<100;i++){LanNode.Message message=new LanNode.Message();message.number=i+1;message.time=i*60000L+1;message.text="中文 English 😊 长消息 "+i+" https://example.com/"+i;message.state="已收到";rows.add(message);}
            LanNode.Message attachment=rows.get(2);attachment.files.add(new Protocol.Attachment(0,"慢目录.txt",3,0));
            FileFeaturesTest.Docs docs=FileFeaturesTest.provider(service);ReceivedStorage storage=new ReceivedStorage(service);storage.choose(android.net.Uri.parse("content://feiq.documents/tree/root"),Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            File local=service.receivedFile(peer,attachment.number,attachment.files.get(0));java.nio.file.Files.write(local.toPath(),new byte[]{1,2,3});android.net.Uri saved=storage.save(local,"慢目录.txt",new LanNode.Transfer());attachment.state="已保存";
            io.submit(()->{for(LanNode.Message message:rows)store.message(peer,message,false,false);}).get();service.active(peer.id());settle(service);docs.forbidMainQueries=true;
            invoke(activity,"open",String.class,peer.id());settle(service);service.remove(activity);View root=(View)field(activity,"root");measure(root,786,1704,true);ScrollView scroll=(ScrollView)field(activity,"scroll");scroll.getViewTreeObserver().dispatchOnPreDraw();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
            Map<?,?> views=(Map<?,?>)field(activity,"messageViews");Map<Object,Object> previous=new HashMap<>();views.forEach(previous::put);
            rows.get(50).state="已送达";renderResolvedMessages(activity,service,rows);shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
            int reused=0;for(Map.Entry<?,?> item:views.entrySet())if(previous.get(item.getKey())==item.getValue())reused++;assertEquals("单条状态变化重建了无关气泡",99,reused);System.out.println("CHAT_ACK_REUSED="+reused+"/100");
            int queries=docs.queries.get();scroll.scrollTo(0,180);View unchanged=(View)views.get("51:false");rows.get(50).state="新的状态";invoke(activity,"renderMessages",List.class,rows);assertSame("滚动中重排了消息",unchanged,views.get("51:false"));
            for(int i=0;i<100;i++)activity.transfersChanged();assertEquals("滚动或进度访问了 SAF",queries,docs.queries.get());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));measure(root,786,1704,true);scroll.getViewTreeObserver().dispatchOnPreDraw();assertNotSame(unchanged,views.get("51:false"));assertEquals("补刷抢走了阅读位置",180,scroll.getScrollY());
            scroll.scrollTo(0,200);invoke(activity,"renderMessages",List.class,new ArrayList<>(rows));
            LanNode.Message sent=new LanNode.Message();sent.number=101;sent.time=6000001;sent.outgoing=true;sent.text="滚动时主动发送";sent.state="等待确认";List<LanNode.Message> withSent=new ArrayList<>(rows);withSent.add(sent);
            invoke(activity,"renderMessages",List.class,withSent);shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));assertTrue("停止滚动后旧快照抹掉了主动发送的新消息",views.containsKey("101:true"));
            invoke(activity,"showHistory",ChatStore.Conversation.class,service.conversations().get(0));settle(service);int hiddenQueries=docs.queries.get();for(int i=0;i<8;i++){activity.changed();activity.transfersChanged();}settle(service);assertEquals("搜索页背后仍在扫描聊天文件",hiddenQueries,docs.queries.get());
            ((android.app.Dialog)field(activity,"historyDialog")).dismiss();settle(service);
            java.nio.file.Files.delete(docs.files.get(android.provider.DocumentsContract.getDocumentId(saved)).toPath());activity.changed();settle(service);assertTrue(descendants((View)field(activity,"messages")).stream().anyMatch(view->view instanceof TextView&&((TextView)view).getText().toString().contains("本机文件已删除")));
        }finally{sc.destroy();}
    }
    @Test public void chatHistorySearchHighlightsTextFilesAndLinksWithoutChangingDraft() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();android.app.Dialog dialog=null;
        try {
            settle(service);ExecutorService io=(ExecutorService)field(service,"io");ChatStore store=(ChatStore)field(service,"store");
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"history-search","host","搜索测试","");
            io.submit(()->{
                LanNode.Message first=new LanNode.Message();first.number=1;first.time=1;first.text="关键词重复 关键词\nhttps://example.com/关键词 😊";first.state="已收到";store.message(peer,first,false,false);
                LanNode.Message file=new LanNode.Message();file.number=2;file.time=2;file.text="文件消息";file.outgoing=true;file.state="已送达";file.files=Collections.singletonList(new Protocol.Attachment(0,"关键词.PNG",40,0));store.message(peer,file,false,false);
                LanNode.Message tail=new LanNode.Message();tail.number=3;tail.time=3;tail.text="长".repeat(650)+"摘要尾部😊";tail.state="已收到";store.message(peer,tail,false,false);
            }).get();service.active(peer.id());settle(service);invoke(activity,"open",String.class,peer.id());settle(service);
            EditText editor=(EditText)field(activity,"editor");editor.setText("搜索不能修改的草稿");
            for(boolean dark:new boolean[]{false,true}) {
                activity.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",dark).apply();invoke(activity,"open",String.class,peer.id());settle(service);
                descendants((View)field(activity,"toolbar")).stream().filter(v->"聊天记录".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().orElseThrow().performClick();dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();settle(service);
                View decor=dialog.getWindow().getDecorView();EditText input=(EditText)descendants(decor).stream().filter(v->"搜索聊天记录".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get();
                ListView results=(ListView)descendants(decor).stream().filter(v->v instanceof ListView).findFirst().get();TextView count=(TextView)descendants(decor).stream().filter(v->"聊天记录搜索结果".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get();
                assertEquals(3,results.getCount());input.setText("关键词");settle(service);assertEquals(2,results.getCount());assertTrue(count.getText().toString().contains("2 条"));
                View first=results.getAdapter().getView(0,null,results);List<TextView> texts=new ArrayList<>();for(View v:descendants(first))if(v instanceof TextView)texts.add((TextView)v);
                TextView content=texts.stream().filter(v->v.getText().toString().contains("https://")).findFirst().get();android.text.Spanned spans=(android.text.Spanned)content.getText();assertEquals(3,spans.getSpans(0,spans.length(),android.text.style.BackgroundColorSpan.class).length);assertEquals(0,spans.getSpans(0,spans.length(),android.text.style.ClickableSpan.class).length);assertFalse(content.isTextSelectable());
                View second=results.getAdapter().getView(1,null,results);TextView name=(TextView)descendants(second).stream().filter(v->v instanceof TextView&&"关键词.PNG".contentEquals(((TextView)v).getText())).findFirst().get();assertEquals(1,((android.text.Spanned)name.getText()).getSpans(0,name.length(),android.text.style.BackgroundColorSpan.class).length);
                dialogScreenshot(dialog,"android-history-search-"+(dark?"dark":"light"));
                input.setText("png");settle(service);assertEquals(1,results.getCount());input.setText("摘要尾部😊");settle(service);assertEquals(1,results.getCount());View tail=results.getAdapter().getView(0,null,results);assertTrue(descendants(tail).stream().anyMatch(v->v instanceof TextView&&((TextView)v).getText().toString().contains("摘要尾部😊")));
                input.setText("不存在");settle(service);assertEquals(0,results.getCount());assertTrue(count.getText().toString().contains("0 条"));input.setText("");settle(service);assertEquals(3,results.getCount());dialog.dismiss();
                assertEquals("搜索不能修改的草稿",((EditText)field(activity,"editor")).getText().toString());
            }
            invoke(activity,"showHistory",ChatStore.Conversation.class,service.conversations().get(0));dialog=(android.app.Dialog)field(activity,"historyDialog");invoke(activity,"open",String.class,"");settle(service);assertFalse(dialog.isShowing());assertNull(field(activity,"historyDialog"));
        } finally {if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void historyResultLocatesExactDirectionPreservesDraftAndRejectsStaleClick() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();android.app.Dialog dialog=null;
        try {
            settle(service);ExecutorService io=(ExecutorService)field(service,"io");ChatStore store=(ChatStore)field(service,"store");
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"locate-history","host","搜索定位","");
            io.submit(()->{for(int index=0;index<520;index++){
                LanNode.Message message=new LanNode.Message();message.number=index/2+1;message.outgoing=index%2==0;message.time=index+1;message.state="已送达";message.text=index==4||index==5?"定位目标关键词":"上下文消息 "+index;store.message(peer,message,false,false);
            }}).get();service.active(peer.id());settle(service);invoke(activity,"open",String.class,peer.id());settle(service);
            EditText editor=(EditText)field(activity,"editor");editor.setText("搜索定位保留草稿");View root=(View)field(activity,"root");measure(root,786,1704,true);
            for(boolean outgoing:new boolean[]{true,false}) {
                invoke(activity,"showHistory",ChatStore.Conversation.class,service.conversations().get(0));settle(service);dialog=(android.app.Dialog)field(activity,"historyDialog");
                View decor=dialog.getWindow().getDecorView();EditText input=(EditText)descendants(decor).stream().filter(view->"搜索聊天记录".contentEquals(view.getContentDescription()==null?"":view.getContentDescription())).findFirst().get();
                ListView results=(ListView)descendants(decor).stream().filter(view->view instanceof ListView).findFirst().get();
                EditText pageNumber=(EditText)descendants(decor).stream().filter(view->"跳转页码".equals(view.getContentDescription())).findFirst().get();
                Button jump=(Button)descendants(decor).stream().filter(view->view instanceof Button && "跳转".contentEquals(((Button)view).getText())).findFirst().get();
                TextView summary=(TextView)descendants(decor).stream().filter(view->"聊天记录搜索结果".equals(view.getContentDescription())).findFirst().get();
                assertTrue(summary.getText().toString().contains("第 1 / 6 页"));
                descendants(decor).stream().filter(view->"第 3 页".equals(view.getContentDescription())).findFirst().get().performClick();settle(service);
                assertTrue(summary.getText().toString().contains("第 3 / 6 页"));assertEquals(160,((LanNode.Message)results.getItemAtPosition(99)).number);
                pageNumber.setText("7");jump.performClick();assertNotNull(pageNumber.getError());
                pageNumber.setText("6");jump.performClick();settle(service);assertTrue(summary.getText().toString().contains("第 6 / 6 页"));assertEquals(20,results.getCount());
                dialogScreenshot(dialog,"android-numbered-pages-"+outgoing);
                input.setText("定位目标关键词");settle(service);assertEquals(2,results.getCount());assertTrue(summary.getText().toString().contains("第 1 / 1 页"));
                measure(decor,786,1440,true);View item=results.getChildAt(outgoing?0:1);assertNotNull(item);
                long down=android.os.SystemClock.uptimeMillis();float tapX=results.getWidth()*.7f,tapY=item.getBottom()-2;
                for(int action:new int[]{MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP}) {
                    MotionEvent tap=MotionEvent.obtain(down,down+(action==MotionEvent.ACTION_UP?70:0),action,tapX,tapY,0);
                    try{results.dispatchTouchEvent(tap);}finally{tap.recycle();}
                }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));assertFalse(dialog.isShowing());settle(service);
                measure(root,786,1704,true);ScrollView scroll=(ScrollView)field(activity,"scroll");scroll.getViewTreeObserver().dispatchOnPreDraw();
                assertEquals("3:"+outgoing,field(activity,"locatedMessage"));assertNull(field(activity,"pendingMessageLocation"));assertEquals("搜索定位保留草稿",editor.getText().toString());
                Map<?,?> views=(Map<?,?>)field(activity,"messageViews");View target=(View)views.get("3:"+outgoing);View targetRow=(View)target.getParent();View otherRow=(View)((View)views.get("3:"+!outgoing)).getParent();assertNull(target.getForeground());assertTrue(targetRow.getBackground() instanceof android.graphics.drawable.ColorDrawable);assertNull(otherRow.getBackground());
                int[] messagePosition=new int[2],viewportPosition=new int[2];target.getLocationInWindow(messagePosition);scroll.getLocationInWindow(viewportPosition);
                assertTrue("定位消息未滚进视口",messagePosition[1]+target.getHeight()>viewportPosition[1]&&messagePosition[1]<viewportPosition[1]+scroll.getHeight());
                screenshot(activity,"android-search-location-"+outgoing);
            }
            ((Button)field(activity,"returnToLatest")).performClick();settle(service);
            assertTrue(((Map<?,?>)field(activity,"messageViews")).containsKey("260:false"));
            invoke(activity,"showHistory",ChatStore.Conversation.class,service.conversations().get(0));settle(service);dialog=(android.app.Dialog)field(activity,"historyDialog");
            ListView oldResults=(ListView)descendants(dialog.getWindow().getDecorView()).stream().filter(view->view instanceof ListView).findFirst().get();View stale=oldResults.getAdapter().getView(0,null,oldResults);
            invoke(activity,"open",String.class,"");stale.performClick();settle(service);assertEquals("",field(activity,"selected"));assertNull(field(activity,"pendingMessageLocation"));assertFalse(dialog.isShowing());
        } finally {if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void settingsTabsShowOnlySelectedPageAndKeepUnsavedChanges() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();android.app.Dialog dialog=null;
        try {
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();View decor=dialog.getWindow().getDecorView();
            EditText name=(EditText)descendants(decor).stream().filter(v->"昵称".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get();name.setText("Tab 未保存昵称");
            String[] names={"通用","外观","文件","诊断"};
            for(int i=0;i<names.length;i++) {
                clickDialogButton(names[i]);for(int j=0;j<4;j++){View page=decor.findViewWithTag("settings-page:"+j);assertEquals(j==i?View.VISIBLE:View.GONE,page.getVisibility());assertEquals(i==j,decor.findViewWithTag("settings-tab:"+j).isSelected());}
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
                    String[] names={"选择保存文件夹","恢复默认目录","打开保存文件夹","迁移应用内已接收文件","聊天记录保存、导入与导出","清理已接收文件","清理发送缓存"};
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
    @Test public void forwardingUsesAvatarRowsAndExplicitSelectionAndFullTextIsSelectable() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();android.app.Dialog dialog=null;
        LanNode.Listener quiet=new LanNode.Listener(){public void peersChanged(){}public void error(String t){}public void message(LanNode.Peer p,LanNode.Message m,boolean update){}};
        int port=TestPorts.chat();
        try(LanNode node=new LanNode(port,true,"ui-forward","host","测试","",quiet)) {
            node.start();settle(service);Field nf=ChatService.class.getDeclaredField("node");nf.setAccessible(true);nf.set(service,node);
            for(int i=0;i<3;i++){LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:"+(32425+i)),"peer"+i,"host",i==0?"upstair win10":"phone","");LanNode.Message m=new LanNode.Message();m.number=i+1;m.time=i+1;m.text="历史";service.incoming(peer,m,false);}
            settle(service);for(ChatStore.Conversation c:service.conversations())c.peer.online=true;
            LanNode.Message message=new LanNode.Message();message.text="正文 中文 👩🏽‍💻\n第二行\n".repeat(3000);
            assertTrue(MessageText.preview(message.text).length()<640);
            Method forward=MainActivity.class.getDeclaredMethod("forward",LanNode.Message.class,LanNode.Peer.class);forward.setAccessible(true);forward.invoke(activity,message,service.conversations().get(0).peer);
            dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();List<View> views=descendants(dialog.getWindow().getDecorView());Button confirm=(Button)views.stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals("确认转发")).findFirst().get();assertFalse(confirm.isEnabled());
            List<View> rows=new ArrayList<>();for(View v:views)if(v.getContentDescription()!=null&&v.getContentDescription().toString().startsWith("转发给 "))rows.add(v);assertEquals(3,rows.size());
            rows.get(0).performClick();assertTrue(confirm.isEnabled());assertTrue(rows.get(0).isSelected());rows.get(1).performClick();assertFalse(rows.get(0).isSelected());assertTrue(rows.get(1).isSelected());
            assertFalse(views.stream().anyMatch(v->v instanceof TextView&&((TextView)v).getText().toString().contains("/peer")));dialogScreenshot(dialog,"android-forward-contact-picker");
            measure(dialog.getWindow().getDecorView(),640,520,true);assertTrue(confirm.getHeight()>0);dialog.dismiss();
            invoke(activity,"showFullText",String.class,message.text);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();TextView full=(TextView)descendants(dialog.getWindow().getDecorView()).stream().filter(v->v instanceof TextView&&message.text.contentEquals(((TextView)v).getText())).findFirst().get();assertTrue(full.isTextSelectable());assertEquals(message.text,full.getText().toString());dialogScreenshot(dialog,"android-full-text-selectable");
        } finally {if(dialog!=null)dialog.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void duplicateConversationNamesStayDistinctAcrossSearchAndOpen() throws Exception {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();
        try {
            settle(service);
            for(int i=1;i<=5;i++) {LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:"+(32424+i)),"phone","host","phone","");LanNode.Message message=new LanNode.Message();message.number=1;message.time=i;message.text="历史 #"+i;message.state="已收到";service.incoming(peer,message,false);settle(service);}
            List<ChatStore.Conversation> all=service.conversations();assertEquals(5,all.stream().map(ChatStore.Conversation::displayName).distinct().count());
            android.app.Notification notification=shadowOf(service.getSystemService(android.app.NotificationManager.class)).getNotification(2);assertNotNull(notification);assertEquals("phone · #5",notification.extras.getString(android.app.Notification.EXTRA_TITLE));
            View root=(View)field(activity,"root");BaseAdapter adapter=(BaseAdapter)field(activity,"adapter");assertEquals(5,adapter.getCount());
            for(int i=0;i<5;i++) {ChatStore.Conversation c=(ChatStore.Conversation)adapter.getItem(i);View row=adapter.getView(i,null,new LinearLayout(activity));measure(row,640,200,false);TextView nameView=(TextView)descendants(row).stream().filter(v->v instanceof TextView&&((TextView)v).getText().toString().equals(c.displayName())).findFirst().get();assertTrue(nameView.getWidth()>0);assertTrue(nameView.getRight()<=((View)nameView.getParent()).getWidth());}
            screenshot(activity,"android-duplicate-conversations");EditText search=(EditText)field(activity,"search");ChatStore.Conversation chosen=all.get(0);String name=chosen.displayName();search.setText("#"+chosen.number);assertEquals(1,adapter.getCount());assertEquals(name,((ChatStore.Conversation)adapter.getItem(0)).displayName());search.setText("");
            ListView list=(ListView)descendants(root).stream().filter(v->v instanceof ListView).findFirst().get();list.performItemClick(adapter.getView(0,null,list),0,adapter.getItemId(0));settle(service);assertEquals(chosen.peer.id(),field(activity,"selected"));assertEquals(name,((TextView)field(activity,"title")).getText().toString());
            assertTrue(descendants((View)field(activity,"messages")).stream().anyMatch(v->v instanceof TextView&&((TextView)v).getText().toString().contains("历史 #"+chosen.number)));
            invoke(activity,"open",String.class,"");
            for(ChatStore.Conversation c:all)service.editConversation(c.peer.id(),"很长很长的同名手机联系人备注",false);settle(service);screenshot(activity,"android-duplicate-long-names");
            adapter=(BaseAdapter)field(activity,"adapter");ChatStore.Conversation longName=(ChatStore.Conversation)adapter.getItem(0);View row=adapter.getView(0,null,new LinearLayout(activity));measure(row,640,200,false);
            TextView caption=(TextView)descendants(row).stream().filter(v->v instanceof TextView&&longName.displayName().contentEquals(((TextView)v).getText())).findFirst().get();android.text.Layout layout=caption.getLayout();assertTrue("长名称未触发窄屏省略",layout.getEllipsisCount(0)>0);assertTrue("省略吞掉会话编号",layout.getEllipsisStart(0)+layout.getEllipsisCount(0)<=caption.length()-longName.nameSuffix().length());
        } finally {ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void duplicateNamesIncludePeersBeyondTheListLimit() throws Exception {
        try(ChatStore store=new ChatStore(RuntimeEnvironment.getApplication())) {
            android.database.sqlite.SQLiteDatabase db=store.getWritableDatabase();db.beginTransaction();
            try {
                for(int i=0;i<=1000;i++) {String name=i==0||i==1000?"phone":"peer-"+i;db.execSQL("INSERT INTO peers(id,endpoint,login,host,name,grp,time,hidden,conversation_number) VALUES(?,?,?,?,?,?,?,?,?)",new Object[]{"127.0.0.1:32425/test-"+i,"127.0.0.1:32425","test-"+i,"host",name,"",1001-i,i==1000?1:0,i+1});}
                db.setTransactionSuccessful();
            } finally {db.endTransaction();}
            List<ChatStore.Conversation> list=store.conversations();assertEquals(1000,list.size());assertEquals("phone · #1",list.get(0).displayName());assertEquals(1,list.stream().filter(c->c.baseDisplayName().equals("phone")).count());
            db.execSQL("UPDATE peers SET pinned=1 WHERE login='test-1000'");list=store.conversations();assertEquals("phone · #1",list.stream().filter(c->c.peer.login.equals("test-0")).findFirst().get().displayName());
        }
    }
    @Test public void versionFourDuplicateNamesMigrateAndNumbersSurviveRestartAndDiscovery() throws Exception {
        Context context=RuntimeEnvironment.getApplication();
        try(android.database.sqlite.SQLiteDatabase db=context.openOrCreateDatabase("chat.db",0,null)) {
            db.execSQL("CREATE TABLE peers (id TEXT PRIMARY KEY,endpoint TEXT,login TEXT,host TEXT,name TEXT,grp TEXT,preview TEXT DEFAULT '',time INTEGER DEFAULT 0,unread INTEGER DEFAULT 0,utf8 INTEGER DEFAULT 0,note TEXT DEFAULT '',pinned INTEGER DEFAULT 0,hidden INTEGER DEFAULT 0)");
            db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY,peer TEXT,packet INTEGER,outgoing INTEGER,time INTEGER,text TEXT,state TEXT,files TEXT,local_files TEXT DEFAULT '[]',UNIQUE(peer,packet,outgoing))");
            for(int i=1;i<=2;i++) {String id="127.0.0.1:32425/phone-"+i;db.execSQL("INSERT INTO peers(id,endpoint,login,host,name,grp,hidden,pinned) VALUES(?,?,?,?,?,?,?,?)",new Object[]{id,"127.0.0.1:32425","phone-"+i,"host","phone","",i==1?1:0,i==1?1:0});db.execSQL("INSERT INTO messages(peer,packet,outgoing,time,text,state,files) VALUES(?,1,0,1,?,'已收到','')",new Object[]{id,"历史 #"+i});}
            db.setVersion(4);
        }
        Map<String,String> names=new HashMap<>();
        try(ChatStore store=new ChatStore(context)) {
            List<ChatStore.Conversation> all=store.conversations();assertEquals(11,store.getReadableDatabase().getVersion());assertEquals(2,all.stream().map(ChatStore.Conversation::displayName).distinct().count());
            for(ChatStore.Conversation c:all) {assertTrue(c.number>0);names.put(c.peer.id(),c.displayName());assertEquals("历史 #"+c.number,store.history(c.peer.id()).get(0).text);store.peer(c.peer);}
            assertTrue(all.get(0).hidden);assertTrue(all.get(0).pinned);
            LanNode.Peer fresh=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32424"),"fresh","host","phone","");store.peer(fresh);assertEquals(3,store.conversations().stream().filter(c->c.peer.id().equals(fresh.id())).findFirst().get().number);
            store.getWritableDatabase().execSQL("VACUUM");
        }
        try(ChatStore store=new ChatStore(context)) {
            for(ChatStore.Conversation c:store.conversations())if(names.containsKey(c.peer.id()))assertEquals(names.get(c.peer.id()),c.displayName());
            List<ChatStore.Conversation> all=store.conversations();store.edit(all.get(0).peer.id(),"我的手机",true);assertEquals("我的手机",store.conversations().get(0).displayName());store.edit(all.get(1).peer.id(),"我的手机",false);assertEquals(2,store.conversations().stream().filter(c->c.baseDisplayName().equals("我的手机")).map(ChatStore.Conversation::displayName).distinct().count());
        }
    }
    @Test public void sendClickShowsImmediatePendingWithoutClearingDraftOrDuplicatingMessage() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();CountDownLatch release=new CountDownLatch(1),blocked=new CountDownLatch(1);ActivityController<MainActivity> ac=null;
        try(java.net.DatagramSocket target=new java.net.DatagramSocket(0,java.net.InetAddress.getLoopbackAddress())) {
            settle(service);int port=TestPorts.chat();
            service.connectionFactory=(prefs,listener)->new LanNode(port,true,"pending-test","test","发送方","test",listener);service.onStartCommand(new Intent(),0,1);settle(service);
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:"+target.getLocalPort()),"pending-peer","test","发送反馈测试","");peer.utf8=true;peer.deviceId="4".repeat(32);peer.fingerprint="d".repeat(64);
            LanNode.Message initial=new LanNode.Message();initial.number=1;initial.time=System.currentTimeMillis();initial.state="已收到";initial.text="发送消息时立即反馈，不会误认为没有点到。";service.incoming(peer,initial,false);settle(service);
            shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
            ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();settle(service);invoke(activity,"open",String.class,peer.id());settle(service);
            ExecutorService io=(ExecutorService)field(service,"io");io.execute(()->{blocked.countDown();try{release.await(10,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}});assertTrue(blocked.await(3,TimeUnit.SECONDS));
            EditText input=(EditText)field(activity,"editor");input.setText("发送中的测试消息");View send=(View)field(activity,"sendButton");send.performClick();send.performClick();
            assertEquals(View.VISIBLE,((TextView)field(activity,"sendStatus")).getVisibility());assertEquals("发送中的测试消息",input.getText().toString());assertFalse(send.isEnabled());screenshot(activity,"android-send-pending");
            release.countDown();settle(service);assertEquals(View.GONE,((TextView)field(activity,"sendStatus")).getVisibility());assertTrue(send.isEnabled());assertEquals("",input.getText().toString());
            ChatStore store=(ChatStore)field(service,"store");assertEquals(1L,io.submit(()->store.history(peer.id()).stream().filter(m->m.outgoing).count()).get().longValue());
        } finally {release.countDown();if(ac!=null)ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void fileProgressRendersPerCardAndUpdatesWithoutRebuildingOrStealingScroll() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();
        try {
            settle(service);LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"progress","test","文件传输测试","");
            LanNode.Message sent=new LanNode.Message();sent.number=88;sent.outgoing=true;sent.time=System.currentTimeMillis();sent.state="已送达";sent.text="";
            sent.files.add(new Protocol.Attachment(0,"大文件.zip",1073741824,0));sent.files.add(new Protocol.Attachment(1,"报告.pdf",2048,0));
            LanNode.Message received=new LanNode.Message();received.number=88;received.time=sent.time;received.state="已收到";received.text="";received.files.add(new Protocol.Attachment(0,"接收文件.mp4",1073741824,0));
            service.incoming(peer,sent,false);service.incoming(peer,received,false);settle(service);invoke(activity,"open",String.class,peer.id());settle(service);service.remove(activity);
            Method progress=ChatService.class.getDeclaredMethod("fileProgress",String.class,long.class,long.class,boolean.class,int.class,String.class,LanNode.Transfer.class);progress.setAccessible(true);
            progress.invoke(service,peer.id(),88L,0L,true,47,"发送中",null);progress.invoke(service,peer.id(),88L,1L,true,0,"等待对方接收",null);
            LanNode.Transfer task=new LanNode.Transfer();Field active=ChatService.class.getDeclaredField("transfer");active.setAccessible(true);active.set(service,task);
            progress.invoke(service,peer.id(),88L,0L,false,26,"接收中 · 点击取消",task);
            List<LanNode.Message> rows=new ArrayList<>(Arrays.asList(sent,received));invoke(activity,"renderMessages",List.class,rows);
            View root=(View)field(activity,"root");measure(root,786,1704,true);activity.transfersChanged();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
            LinearLayout messages=(LinearLayout)field(activity,"messages");List<FileBadge> bars=new ArrayList<>();for(View v:descendants(messages))if(v instanceof FileBadge)bars.add((FileBadge)v);
            assertEquals(3,bars.size());assertEquals(47,bars.get(0).getProgress());assertEquals(0,bars.get(1).getProgress());assertEquals(26,bars.get(2).getProgress());
            assertEquals(FileBadge.SENDING,bars.get(0).mode());assertEquals("ZIP",bars.get(0).extension());assertEquals(FileBadge.FILE,bars.get(1).mode());assertEquals("PDF",bars.get(1).extension());assertEquals(FileBadge.RECEIVING,bars.get(2).mode());
            screenshot(activity,"android-file-progress");
            List<View> bubbles=new ArrayList<>();for(View v:descendants(messages))if(v.getBackground() instanceof BubbleDrawable)bubbles.add(v);
            float density=activity.getResources().getDisplayMetrics().density;
            assertTrue("发送气泡留白过大",bubbles.get(0).getHeight()<260*density);assertTrue("接收气泡留白过大",bubbles.get(1).getHeight()<150*density);
            for(int i=0;i<16;i++){LanNode.Message m=new LanNode.Message();m.number=100+i;m.time=sent.time;m.text="用于检查阅读位置的旧消息";m.state="已收到";rows.add(m);}
            invoke(activity,"renderMessages",List.class,rows);measure(root,786,1704,true);ScrollView scroll=(ScrollView)field(activity,"scroll");scroll.scrollTo(0,150);int y=scroll.getScrollY();View first=messages.getChildAt(1);
            progress.invoke(service,peer.id(),88L,0L,true,83,"发送中",null);activity.transfersChanged();assertSame(first,messages.getChildAt(1));assertEquals(y,scroll.getScrollY());assertEquals(26,service.progress(peer.id(),88,0,false).percent);
            service.cancelFile("other-peer",88,0);assertFalse(task.isCancelled());service.cancelFile(peer.id(),88,0);assertTrue(task.isCancelled());active.set(service,null);
            TextView common=(TextView)field(activity,"transferStatus");assertEquals(View.GONE,common.getVisibility());
        } finally {ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void sentImagePreviewPersistsAndMissingCacheKeepsFileActions() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();
        try {
            settle(service);LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"preview","test","图片接收方","");
            File folder=new File(service.getFilesDir(),"offers/"+UUID.randomUUID());assertTrue(folder.mkdirs());File image=new File(folder,"发送图片.png"),document=new File(folder,"报告.txt");
            Bitmap original=Bitmap.createBitmap(120,80,Bitmap.Config.ARGB_8888);original.eraseColor(Color.rgb(240,150,35));try(OutputStream out=new FileOutputStream(image)){assertTrue(original.compress(Bitmap.CompressFormat.PNG,100,out));}finally{original.recycle();}
            java.nio.file.Files.write(document.toPath(),"普通文件保持文件卡片".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            LanNode.Message message=new LanNode.Message();message.number=66;message.outgoing=true;message.time=System.currentTimeMillis();message.state="已送达";message.text="";
            message.files.add(new Protocol.Attachment(0,image.getName(),image.length(),0));message.files.add(new Protocol.Attachment(1,document.getName(),document.length(),0));message.localPaths.add(image.getPath());message.localPaths.add(document.getPath());
            ChatStore store=(ChatStore)field(service,"store");ExecutorService io=(ExecutorService)field(service,"io");io.submit(()->store.message(peer,message,false,true)).get();
            List<LanNode.Message> persisted=io.submit(()->store.history(peer.id())).get();assertEquals(message.localPaths,persisted.get(0).localPaths);
            invoke(activity,"open",String.class,peer.id());settle(service);service.remove(activity);
            ReceivedFileProvider provider=new ReceivedFileProvider();android.content.pm.ProviderInfo info=new android.content.pm.ProviderInfo();info.authority=activity.getPackageName()+".received";info.grantUriPermissions=true;provider.attachInfo(activity,info);org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(info.authority,provider);
            android.net.Uri uri=ReceivedFileProvider.uri(activity,image,image.getName());Bitmap decoded=MediaPreview.image(activity,uri,480);assertEquals(120,decoded.getWidth());decoded.recycle();
            renderResolvedMessages(activity,service,persisted);View root=(View)field(activity,"root");measure(root,786,1704,true);
            LinearLayout messages=(LinearLayout)field(activity,"messages");assertEquals(1,descendants(messages).stream().filter(v->v.getContentDescription()!=null&&v.getContentDescription().toString().endsWith("，媒体预览")).count());
            ImageView picture=(ImageView)descendants(messages).stream().filter(v->v instanceof ImageView).findFirst().get();for(int i=0;i<60&&picture.getDrawable()==null;i++){Thread.sleep(20);shadowOf(Looper.getMainLooper()).idle();}assertNotNull("发出的图片没有解码预览",picture.getDrawable());
            assertEquals(1,descendants(messages).stream().filter(v->v.getBackground() instanceof BubbleDrawable).count());screenshot(activity,"android-sent-image-preview");
            View card=descendants(messages).stream().filter(v->"报告.txt，文件操作".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get();card.performClick();awaitFileQuery(activity);android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();assertTrue(dialog.isShowing());assertTrue(descendants(dialog.getWindow().getDecorView()).stream().anyMatch(v->v instanceof Button&&((Button)v).getText().toString().equals("打开文件")));dialog.dismiss();
            java.nio.file.Files.delete(image.toPath());renderResolvedMessages(activity,service,persisted);shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));assertEquals(0,descendants(messages).stream().filter(v->v.getContentDescription()!=null&&v.getContentDescription().toString().endsWith("，媒体预览")).count());assertTrue(descendants(messages).stream().anyMatch(v->v.getContentDescription()!=null&&v.getContentDescription().toString().contains("文件已删除或不可用")));
        } finally {ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void mediaBubblesKeepAspectRatioOverlayMenuAndStableDecodedLayout() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();
        try {
            settle(service);LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"media-polish","test","图片比例与中文 English 文件名","");
            ReceivedFileProvider provider=new ReceivedFileProvider();android.content.pm.ProviderInfo info=new android.content.pm.ProviderInfo();info.authority=activity.getPackageName()+".received";info.grantUriPermissions=true;provider.attachInfo(activity,info);org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(info.authority,provider);
            File folder=new File(service.getFilesDir(),"offers/"+UUID.randomUUID());assertTrue(folder.mkdirs());List<LanNode.Message> rows=new ArrayList<>();
            int[][] dimensions={{240,480},{600,240},{20,20}};
            for(int i=0;i<dimensions.length;i++) {
                Bitmap image=Bitmap.createBitmap(dimensions[i][0],dimensions[i][1],Bitmap.Config.ARGB_8888);Canvas canvas=new Canvas(image);canvas.drawColor(0xffd5c9af);Paint paint=new Paint();paint.setColor(0xff456b64);canvas.drawRect(0,image.getHeight()/2f,image.getWidth(),image.getHeight(),paint);paint.setColor(0xffe7b966);canvas.drawCircle(image.getWidth()*.65f,image.getHeight()*.3f,image.getWidth()*.12f,paint);
                File file=new File(folder,"图片 中文 English "+i+".png");try(OutputStream out=new FileOutputStream(file)){assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,out));}finally{image.recycle();}
                LanNode.Message message=new LanNode.Message();message.number=900+i;message.outgoing=true;message.time=System.currentTimeMillis()+i;message.state="已送达";message.text="";message.files.add(new Protocol.Attachment(0,file.getName(),file.length(),0));message.localPaths.add(file.getPath());rows.add(message);service.incoming(peer,message,false);
            }
            settle(service);
            for(boolean dark:new boolean[]{false,true}) {
                if(dark){for(int index=0;index<rows.size();index++){LanNode.Message fresh=rows.get(index).copy();fresh.number+=100;rows.set(index,fresh);service.incoming(peer,fresh,false);}settle(service);}
                service.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",dark).commit();invoke(activity,"open",String.class,"");invoke(activity,"open",String.class,peer.id());settle(service);service.remove(activity);
                renderResolvedMessages(activity,service,rows);View root=(View)field(activity,"root");measure(root,786,1704,true);
                List<View> frames=new ArrayList<>();for(View view:descendants((View)field(activity,"messages")))if(view.getContentDescription()!=null&&view.getContentDescription().toString().endsWith("，媒体预览"))frames.add(view);
                assertEquals(3,frames.size());float density=activity.getResources().getDisplayMetrics().density;
                assertEquals(.5,(double)frames.get(0).getWidth()/frames.get(0).getHeight(),.01);assertEquals(2.5,(double)frames.get(1).getWidth()/frames.get(1).getHeight(),.03);
                for(View frame:frames) {
                    View bubble=(View)frame.getParent();assertTrue("图片外仍有独立说明/时间留白",bubble.getHeight()-frame.getHeight()<=8*density);
                    TextView stamp=(TextView)descendants(frame).stream().filter(v->"消息操作：复制、转发、引用、删除、删除文件、多选".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get();assertSame(frame,stamp.getParent());assertTrue(stamp.getHeight()>=36*density);assertTrue(stamp.getBottom()<=frame.getHeight());
                }
                ScrollView scroll=(ScrollView)field(activity,"scroll");scroll.getViewTreeObserver().dispatchOnPreDraw();scroll.scrollTo(0,100);int before=scroll.getScrollY(),height=frames.get(0).getHeight();
                ((ExecutorService)field(field(activity,"media"),"worker")).submit(()->{}).get(5,TimeUnit.SECONDS);shadowOf(Looper.getMainLooper()).idle();measure(root,786,1704,true);
                assertNotNull(((ImageView)((ViewGroup)frames.get(0)).getChildAt(0)).getDrawable());assertEquals(height,frames.get(0).getHeight());assertEquals("缩略图完成抢走阅读位置",before,scroll.getScrollY());
                scroll.scrollTo(0,0);snapshotView(root,"android-media-polish-"+(dark?"dark":"light"));
                Method progress=ChatService.class.getDeclaredMethod("fileProgress",String.class,long.class,long.class,boolean.class,int.class,String.class,double.class,LanNode.Transfer.class);progress.setAccessible(true);
                FrameLayout frame=(FrameLayout)frames.get(0);MediaPreview.Picture picture=(MediaPreview.Picture)frame.getChildAt(0);
                String[] phases={"等待对方接收","发送中","已发送，等待校验保存","对方已校验保存","重新发送中","重新发送完毕，等待校验保存","对方已校验保存"};
                int[] percents={0,42,100,100,27,100,100},rings={-1,42,100,-1,27,100,-1};
                for(int phase=0;phase<phases.length;phase++) {
                    progress.invoke(service,peer.id(),rows.get(0).number,0L,true,percents[phase],phases[phase],phase==1?1572864.0:0.0,null);
                    activity.transfersChanged();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400));measure(root,786,1704,true);
                    final String prefix=percents[phase]+"% · ";
                    TextView badge=(TextView)descendants(frame).stream().filter(v->v instanceof TextView&&((TextView)v).getText().toString().startsWith(prefix)).findFirst().orElseThrow(()->new AssertionError("媒体卡没有百分比："+prefix));
                    assertTrue(badge.getText().toString().contains(phases[phase]));assertEquals(phase==1,badge.getText().toString().contains("/s"));assertEquals(rings[phase],picture.progress());
                    if(phase==2)snapshotView(root,"android-progress-"+(dark?"dark":"light"));
                    if(phase==4){settle(service);ChatStore.TransferState stored=((ChatStore)field(service,"store")).transfer(ChatService.fileKey(peer.id(),rows.get(0).number,0,true));assertEquals("对方已校验保存",stored.state);assertEquals(100,stored.percent);}
                }
                for(String late:new String[]{"发送中","文件已删除或不可用","设备信任已撤销，已停止发送"}){
                    progress.invoke(service,peer.id(),rows.get(0).number,0L,true,20,late,0.0,null);
                    assertEquals("对方已校验保存",service.progress(peer.id(),rows.get(0).number,0,true).state);
                }
                View stamp=descendants(frames.get(0)).stream().filter(v->"消息操作：复制、转发、引用、删除、删除文件、多选".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get();assertTrue(stamp.performClick());PopupWindow popup=(PopupWindow)field(activity,"messageActionPopup");assertTrue(popup.isShowing());popup.dismiss();
                ((View)frames.get(1)).performLongClick();popup=(PopupWindow)field(activity,"messageActionPopup");assertTrue(popup.isShowing());
                Button files=(Button)descendants(popup.getContentView()).stream().filter(v->v instanceof Button&&"文件操作".contentEquals(((Button)v).getText())).findFirst().get();files.performClick();awaitFileQuery(activity);
                android.app.Dialog menu=org.robolectric.shadows.ShadowDialog.getLatestDialog();assertTrue(menu.isShowing());assertTrue(descendants(menu.getWindow().getDecorView()).stream().anyMatch(v->v instanceof Button&&((Button)v).getText().toString().equals("打开文件")));menu.dismiss();
            }
        } finally {ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void emojiPickerInsertsAtCursorAndProtectsLengthAndChangedConversation() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();
        try {
            settle(service);invoke(activity,"open",String.class,"emoji-test");EditText input=(EditText)field(activity,"editor");input.setText("AB");input.setSelection(1);
            View button=descendants((View)field(activity,"root")).stream().filter(v->"表情".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().get();button.performClick();shadowOf(Looper.getMainLooper()).idle();
            android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();assertTrue(dialog.isShowing());dialogScreenshot(dialog,"android-emoji-picker");
            Button smile=(Button)descendants(dialog.getWindow().getDecorView()).stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals("😀")).findFirst().get();smile.performClick();assertEquals("A😀B",input.getText().toString());assertEquals(3,input.getSelectionStart());
            input.setText("a".repeat(17999));assertTrue(MainActivity.insertEmoji(input,"👨‍👩‍👧‍👦",17999,17999));
            EditText longDraft=new EditText(activity);longDraft.setText("a".repeat(MessageText.INPUT_LIMIT-1));
            assertFalse(MainActivity.insertEmoji(longDraft,"😀",longDraft.length(),longDraft.length()));assertEquals(MessageText.INPUT_LIMIT-1,longDraft.length());
            input.setText("旧草稿");button.performClick();shadowOf(Looper.getMainLooper()).idle();dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();Button old=(Button)descendants(dialog.getWindow().getDecorView()).stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals("😀")).findFirst().get();invoke(activity,"open",String.class,"other-emoji");old.performClick();assertEquals("",((EditText)field(activity,"editor")).getText().toString());
        }finally{ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void emojiAvatarsShareWindowsMappingAndRenderAllBuiltIns() throws Exception {
        Context context=RuntimeEnvironment.getApplication();EmojiAvatars avatars=EmojiAvatars.get(context);
        assertEquals(24,avatars.count());assertSame(avatars,EmojiAvatars.get(context));assertEquals(0,avatars.index(null));
        assertEquals(480,avatars.atlas.getWidth());assertEquals(320,avatars.atlas.getHeight());
        for(int y=0;y<320;y++)for(int x=0;x<480;x++)if(x%80<4||x%80>=76||y%80<4||y%80>=76)assertEquals("头像透明隔离边丢失",0,Color.alpha(avatars.atlas.getPixel(x,y)));
        String[] identities={"","127.0.0.1:2425/ghost","127.0.0.1:2425/alien","192.168.1.8:2425/测试😀"};int[] expected={0,18,2,17};
        for(int i=0;i<identities.length;i++)assertEquals("双端映射不一致",expected[i],avatars.index(identities[i]));
        for(boolean dark:new boolean[]{false,true}) {
            Bitmap gallery=Bitmap.createBitmap(720,480,Bitmap.Config.ARGB_8888);
            try {
                Canvas canvas=new Canvas(gallery);canvas.drawColor(dark?0xff17212b:Color.WHITE);Paint label=new Paint(Paint.ANTI_ALIAS_FLAG);label.setColor(dark?Color.WHITE:0xff17212b);label.setTextSize(14);label.setTextAlign(Paint.Align.CENTER);
                for(int i=0;i<24;i++) {
                    String identity=Character.toString((char)('0'+i));assertEquals(i,avatars.index(identity));
                    Bitmap image=Bitmap.createBitmap(88,88,Bitmap.Config.ARGB_8888);
                    try {
                        AvatarDrawable drawable=new AvatarDrawable(context,identity,i%2==0,8);drawable.setBounds(0,0,88,88);drawable.draw(new Canvas(image));
                        Set<Integer> colors=new HashSet<>();for(int y=24;y<64;y++)for(int x=24;x<64;x++)colors.add(image.getPixel(x,y));assertTrue("头像空白或单色："+i,colors.size()>12);assertEquals(0,Color.alpha(image.getPixel(0,0)));
                        canvas.drawBitmap(image,i%6*120+16,i/6*120+5,null);
                    } finally {image.recycle();}
                    canvas.drawText(avatars.description(i),i%6*120+60,i/6*120+110,label);
                }
                File dir=new File(System.getProperty("feiq.previewDir"));dir.mkdirs();
                try(OutputStream output=new FileOutputStream(new File(dir,"android-emoji-avatars-"+(dark?"dark":"light")+".png"))){gallery.compress(Bitmap.CompressFormat.PNG,100,output);}
            } finally {gallery.recycle();}
        }
    }
    @Test public void onlineAvatarDotRendersAndClearsWithoutChangingTheFace() throws Exception {
        float density=RuntimeEnvironment.getApplication().getResources().getDisplayMetrics().density;
        for(int faceSize:new int[]{42,56,84,112}) {
            int halo=(int)Math.ceil(faceSize*.1f),size=faceSize+halo*2;
            Bitmap offline=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888),online=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888),restored=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888);
            try {
                AvatarDrawable avatar=new AvatarDrawable(RuntimeEnvironment.getApplication(),"127.0.0.1:2425/ghost",false,halo,Color.WHITE,0xff3cb34f);avatar.setBounds(0,0,size,size);avatar.draw(new Canvas(offline));
                avatar.setOnline(true);avatar.draw(new Canvas(online));assertTrue(avatar.isOnline());
                assertEquals(offline.getPixel(size/2,size/2),online.getPixel(size/2,size/2));
                // 与 Windows 相同：在线绿点位于右下角并带底色描边，绿点以外的头像像素与离线完全一致。
                int center=Math.round(halo+faceSize-Math.max(9*density,faceSize*.3f)*.36f);
                assertEquals(0xff3cb34f,online.getPixel(center,center));assertNotEquals(0xff3cb34f,offline.getPixel(center,center));
                for(int y=0;y<size;y++)for(int x=0;x<size;x++)if(offline.getPixel(x,y)!=online.getPixel(x,y))assertTrue("绿点之外的头像被改动："+x+","+y,x>=size/2&&y>=size/2);
                assertEquals(0,Color.alpha(online.getPixel(0,0)));assertEquals(0,Color.alpha(online.getPixel(size/2,halo/2)));
                avatar.setOnline(false);avatar.draw(new Canvas(restored));assertTrue("离线后绿点残留",offline.sameAs(restored));
            } finally {offline.recycle();online.recycle();restored.recycle();}
        }
    }
    @Test public void presenceRefreshesInConversationListAndOpenChatInBothThemes() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();
        try {
            settle(service);List<ChatStore.Conversation> rows=new ArrayList<>();
            for(int i=0;i<2;i++) { ChatStore.Conversation c=new ChatStore.Conversation();c.peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:"+(32425+i)),"presence"+i,"test",i==0?"在线联系人":"离线联系人","");c.peer.online=i==0;c.preview="头像状态验证";rows.add(c); }
            Field conversations=ChatService.class.getDeclaredField("conversations");conversations.setAccessible(true);
            for(boolean dark:new boolean[]{false,true}) {
                activity.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",dark).putString("accent","purple").apply();
                invoke(activity,"open",String.class,"");settle(service);conversations.set(service,rows);activity.changed();screenshot(activity,"android-presence-list-"+(dark?"dark":"light"));
                ListView list=(ListView)field(activity,"list");
                for(int i=0;i<2;i++) { View row=list.getAdapter().getView(i,null,list);TextView portrait=(TextView)descendants(row).stream().filter(v->v.getBackground() instanceof AvatarDrawable).findFirst().get();assertEquals(i==0,((AvatarDrawable)portrait.getBackground()).isOnline()); }
                invoke(activity,"open",String.class,rows.get(0).peer.id());settle(service);conversations.set(service,rows);activity.changed();
                TextView portrait=(TextView)field(activity,"chatAvatar");assertTrue(((AvatarDrawable)portrait.getBackground()).isOnline());screenshot(activity,"android-presence-chat-"+(dark?"dark":"light"));
                assertEquals("",portrait.getText().toString());AvatarDrawable original=(AvatarDrawable)portrait.getBackground();assertEquals(EmojiAvatars.get(activity).index(rows.get(0).peer.id()),original.avatarIndex());
                rows.get(0).note="刚改的备注";activity.changed();assertSame("改备注不应重新分配头像",original,portrait.getBackground());assertTrue(portrait.getContentDescription().toString().startsWith("刚改的备注"));
                Method bind=MainActivity.class.getDeclaredMethod("bindAvatar",TextView.class,String.class,String.class,boolean.class,String.class);bind.setAccessible(true);
                bind.invoke(activity,portrait,"0","同名联系人",false,null);assertEquals(0,((AvatarDrawable)portrait.getBackground()).avatarIndex());
                bind.invoke(activity,portrait,"1","同名联系人",true,null);assertEquals(1,((AvatarDrawable)portrait.getBackground()).avatarIndex());activity.changed();
                rows.get(0).peer.online=false;activity.changed();assertFalse(((AvatarDrawable)portrait.getBackground()).isOnline());assertTrue(portrait.getContentDescription().toString().endsWith("离线"));
                rows.get(0).peer.online=true;activity.changed();assertTrue(((AvatarDrawable)portrait.getBackground()).isOnline());
            }
        } finally {ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void bubbleTailRendersMirroredWithRoundedCorners() throws Exception {
        Bitmap out=Bitmap.createBitmap(220,100,Bitmap.Config.ARGB_8888),in=Bitmap.createBitmap(220,100,Bitmap.Config.ARGB_8888),grouped=Bitmap.createBitmap(220,100,Bitmap.Config.ARGB_8888);
        try {
            BubbleDrawable right=new BubbleDrawable(Color.BLUE,1,true),left=new BubbleDrawable(Color.BLUE,1,false);
            right.setBounds(0,0,220,100);left.setBounds(0,0,220,100);right.draw(new Canvas(out));left.draw(new Canvas(in));
            // 与 Windows 相同：组尾尾巴在右下角向外弯，右上角是大圆角，不再有顶部尖角。
            assertEquals(0,Color.alpha(out.getPixel(0,0)));assertTrue(Color.alpha(out.getPixel(215,98))>0);assertEquals(0,Color.alpha(out.getPixel(216,16)));assertEquals(0,Color.alpha(out.getPixel(210,2)));
            File dir=new File(System.getProperty("feiq.previewDir"));dir.mkdirs();
            try(OutputStream stream=new FileOutputStream(new File(dir,"bubble-tail.png"))){out.compress(Bitmap.CompressFormat.PNG,100,stream);}
            int maxDifference=0;for(int y=0;y<100;y++)for(int x=0;x<220;x++) maxDifference=Math.max(maxDifference,Math.abs(Color.alpha(out.getPixel(x,y))-Color.alpha(in.getPixel(219-x,y))));
            // Skia 对相反绕向的曲线有子像素覆盖差异；只容许边缘抗锯齿误差，不容许错位或漏画。
            assertTrue("镜像边缘最大 alpha 差："+maxDifference,maxDifference<=32);
            // 组内中间气泡：尾巴一侧上下改用小圆角，不画尾巴。
            BubbleDrawable middle=new BubbleDrawable(Color.BLUE,0,1,true,false,false);middle.setBounds(0,0,220,100);middle.draw(new Canvas(grouped));
            assertEquals(0,Color.alpha(grouped.getPixel(215,98)));assertTrue(Color.alpha(grouped.getPixel(210,2))>0);assertTrue(Color.alpha(grouped.getPixel(210,97))>0);
        } finally {out.recycle();in.recycle();grouped.recycle();}
    }
    @Test public void messagesGroupLikeWindowsWithDatePills() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();settle(service);
        service.remove(activity);Field serviceField=MainActivity.class.getDeclaredField("service");serviceField.setAccessible(true);serviceField.set(activity,null);
        try {
            invoke(activity,"open",String.class,"group-test");
            Calendar today=Calendar.getInstance();today.set(Calendar.HOUR_OF_DAY,10);today.set(Calendar.MINUTE,0);today.set(Calendar.SECOND,0);today.set(Calendar.MILLISECOND,0);
            long base=today.getTimeInMillis();long[] times={base-12*3600000L,base,base+60000,base+120000,base+180000,base+1200000};boolean[] outgoing={false,true,true,true,false,true};
            List<LanNode.Message> rows=new ArrayList<>();
            for(int i=0;i<times.length;i++){LanNode.Message m=new LanNode.Message();m.number=i+1;m.time=times[i];m.outgoing=outgoing[i];m.text="分组消息 "+i;m.state=outgoing[i]?"已送达":"已收到";rows.add(m);}
            invoke(activity,"renderMessages",List.class,rows);measure((View)field(activity,"root"),786,1704,true);screenshot(activity,"android-message-groups");
            LinearLayout messages=(LinearLayout)field(activity,"messages");List<String> pills=new ArrayList<>();List<View> bubbles=new ArrayList<>();
            for(int i=0;i<messages.getChildCount();i++){View child=messages.getChildAt(i);if(child instanceof TextView)pills.add(((TextView)child).getText().toString());else for(View view:descendants(child))if(view.getBackground() instanceof BubbleDrawable)bubbles.add(view);}
            assertEquals(Arrays.asList("昨天","今天"),pills);assertEquals(times.length,bubbles.size());
            // 隔日的单条与今天三条连续发出各成一组；相隔超过 5 分钟或换边重新分组。
            boolean[] first={true,true,false,false,true,true},last={true,false,false,true,true,true};float density=activity.getResources().getDisplayMetrics().density;
            for(int i=0;i<bubbles.size();i++) {
                BubbleDrawable shape=(BubbleDrawable)bubbles.get(i).getBackground();
                assertEquals("组首："+i,first[i],field(shape,"first"));assertEquals("组尾："+i,last[i],field(shape,"last"));
                assertEquals("组间距："+i,Math.round((last[i]?10:3)*density),((LinearLayout.LayoutParams)((View)bubbles.get(i).getParent()).getLayoutParams()).bottomMargin);
            }
        } finally {ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void chatWallpaperUsesWindowsGradientDoodlesAndWaves() throws Exception {
        Context context=RuntimeEnvironment.getApplication();int[] walls={0xffd6e9fa,0xffc6d6f6,0xffcbe5ee,0xffdbd6f5};int wall=0xffd1dff5;
        File dir=new File(System.getProperty("feiq.previewDir"));dir.mkdirs();
        for(String pattern:new String[]{"none","orbits","lines"}) {
            ChatWallpaper paper=new ChatWallpaper(context,walls,wall,0xff3390ec,false,pattern,null);paper.setBounds(0,0,393,600);
            Bitmap image=Bitmap.createBitmap(393,600,Bitmap.Config.ARGB_8888);
            try {
                paper.draw(new Canvas(image));
                try(OutputStream stream=new FileOutputStream(new File(dir,"android-wallpaper-"+pattern+".png"))){assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,stream));}
                Set<Integer> colors=new HashSet<>();for(int y=0;y<600;y+=3)for(int x=0;x<393;x+=3)colors.add(image.getPixel(x,y));
                if(pattern.equals("none")) {assertEquals(Collections.singleton(wall),colors);continue;}
                // 四色渐变：四个锚点附近颜色明显不同；图案层确实画出线稿（涂鸦块有墨迹，或波纹路径非空）。
                Bitmap gradient=(Bitmap)field(paper,"gradient");assertEquals(40,gradient.getWidth());assertNotEquals(gradient.getPixel(32,5),gradient.getPixel(7,47));assertTrue("渐变过于单一："+colors.size(),colors.size()>40);
                if(pattern.equals("orbits")){Bitmap tile=(Bitmap)field(paper,"tile");int ink=0;for(int y=0;y<tile.getHeight();y+=2)for(int x=0;x<tile.getWidth();x+=2)if(Color.alpha(tile.getPixel(x,y))>0)ink++;assertTrue("涂鸦缺失",ink>200);}
                else assertTrue("波纹缺失",((Path[])field(paper,"waves")).length>10);
            } finally {image.recycle();}
        }
    }
    // Robolectric 不绘制厂商原生浮动工具栏；用可观测 ActionMode 核验真实 View 事件分发与生命周期。
    private static final class SelectionMode extends ActionMode {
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
    private static void tap(java.util.function.Consumer<MotionEvent> dispatch,float x,float y) {
        long now=android.os.SystemClock.uptimeMillis();
        for(int action:new int[]{MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP}) { MotionEvent event=MotionEvent.obtain(now,now+10,action,x,y,0);try { dispatch.accept(event); } finally { event.recycle(); } }
        shadowOf(Looper.getMainLooper()).idle();
    }
    @Test public void nativeSelectionDismissesOutsideWithoutEatingClicksAndKeepsOwnerGestures() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(sc.get(),ChatService.class),sc.get().onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup(); MainActivity activity=ac.get();
        try {
            View root=(View)field(activity,"root");measure(activity.getWindow().getDecorView(),786,1704,true);
            EditText input=(EditText)field(activity,"search");input.setText("原生选区与空白取消");input.requestFocus();input.setSelection(0,2);
            SelectionMode mode=new SelectionMode(input,input.getCustomSelectionActionModeCallback());
            int[] point=new int[2];input.getLocationOnScreen(point);
            tap(e->activity.dispatchTouchEvent(e),point[0]+input.getWidth()/2f,point[1]+input.getHeight()/2f);assertEquals(0,mode.finishes);
            Button target=(Button)field(activity,"connect");java.util.concurrent.atomic.AtomicBoolean clicked=new java.util.concurrent.atomic.AtomicBoolean();target.setOnClickListener(v->clicked.set(true));target.getLocationOnScreen(point);
            tap(e->activity.dispatchTouchEvent(e),point[0]+target.getWidth()/2f,point[1]+target.getHeight()/2f);
            assertEquals(1,mode.finishes);assertTrue("关闭选区不应吞掉按钮点击",clicked.get());assertEquals("原生选区与空白取消",input.getText().toString());
            TextView content=new TextView(activity);content.setText("聊天正文可以选择复制");invoke(activity,"selectable",TextView.class,content);
            ((LinearLayout)field(activity,"body")).addView(content,0);measure(root,786,1704,true);
            SelectionMode bodyMode=new SelectionMode(content,content.getCustomSelectionActionModeCallback());
            tap(e->activity.dispatchTouchEvent(e),780,850);assertEquals(1,bodyMode.finishes);
            SelectionMode old=new SelectionMode(input,input.getCustomInsertionActionModeCallback());SelectionMode next=new SelectionMode(content,content.getCustomSelectionActionModeCallback());
            old.callback.onDestroyActionMode(old);assertSame(next,field(activity,"selectionMode"));
            invoke(activity,"open",String.class,"");assertEquals(1,next.finishes);assertNull(field(activity,"selectionOwner"));
        } finally { ac.pause().stop().destroy();sc.destroy(); }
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
    private static int restoreStarts(android.app.Application application) {
        int count=0;Intent intent;
        // BIND_AUTO_CREATE 在 Robolectric 也记录一条无 action 的启动，不等于前台恢复请求。
        while((intent=shadowOf(application).getNextStartedService())!=null) if("restore".equals(intent.getAction())) count++;
        return count;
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
    private static Object field(Object object,String name) throws Exception { Field f=object.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(object); }
    @SuppressWarnings("unchecked") private static void renderResolvedMessages(MainActivity activity,ChatService service,List<LanNode.Message> rows)throws Exception {
        String peer=(String)field(activity,"selected");Map<String,ChatService.FileProgress> progress=new HashMap<>((Map<String,ChatService.FileProgress>)field(service,"fileProgress"));
        ChatService.ChatPage page=((ExecutorService)field(service,"io")).submit(()->service.resolveChatPage(peer,rows,progress,()->true)).get(5,TimeUnit.SECONDS);
        invoke(activity,"renderChatPage",ChatService.ChatPage.class,page);
    }
    private static Object invoke(Object object,String name,Class<?> type,Object value) throws Exception { Method m=object.getClass().getDeclaredMethod(name,type); m.setAccessible(true); return m.invoke(object,value); }
    static void awaitFileQuery(MainActivity activity)throws Exception {
        ((java.util.concurrent.ExecutorService)field(activity,"fileQueries")).submit(()->{}).get(5,java.util.concurrent.TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
    }
    private static void settle(ChatService service) throws Exception {
        ExecutorService io=(ExecutorService)field(service,"io");
        ExecutorService archive=(ExecutorService)field(service,"archive");
        for(int i=0;i<3;i++) { io.submit(()->{}).get(5,TimeUnit.SECONDS);archive.submit(()->{}).get(5,TimeUnit.SECONDS); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)); }
    }
    private static void screenshot(MainActivity activity,String name) throws Exception {
        View view=(View)field(activity,"root");
        view.measure(View.MeasureSpec.makeMeasureSpec(786,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(1704,View.MeasureSpec.EXACTLY)); view.layout(0,0,786,1704);
        Bitmap bitmap=Bitmap.createBitmap(786,1704,Bitmap.Config.ARGB_8888); view.draw(new Canvas(bitmap));
        File dir=new File(System.getProperty("feiq.previewDir")); if(!dir.isDirectory()&&!dir.mkdirs()) throw new IOException("无法创建渲染输出目录");
        try(OutputStream stream=new FileOutputStream(new File(dir,name+".png"))) { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,stream)); }
        bitmap.recycle();
    }
    private static ScrollView findScroller(View view) {
        if(view instanceof ScrollView) return (ScrollView)view;
        if(view instanceof ViewGroup) for(int i=0;i<((ViewGroup)view).getChildCount();i++) { ScrollView found=findScroller(((ViewGroup)view).getChildAt(i)); if(found!=null) return found; }
        return null;
    }
    private static java.util.List<View> descendants(View root) {
        java.util.List<View> all=new ArrayList<>();all.add(root);
        if(root instanceof ViewGroup) for(int i=0;i<((ViewGroup)root).getChildCount();i++) all.addAll(descendants(((ViewGroup)root).getChildAt(i)));
        return all;
    }
    private static void measure(View view,int width,int height,boolean exact) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,exact?View.MeasureSpec.EXACTLY:View.MeasureSpec.AT_MOST));
        view.layout(0,0,view.getMeasuredWidth(),view.getMeasuredHeight());
    }
    private static void snapshotView(View view,String name)throws Exception {
        Bitmap image=Bitmap.createBitmap(view.getWidth(),view.getHeight(),Bitmap.Config.ARGB_8888);Canvas canvas=new Canvas(image);canvas.translate(-view.getScrollX(),-view.getScrollY());view.draw(canvas);
        try(OutputStream output=new FileOutputStream(new File(System.getProperty("feiq.previewDir"),name+".png"))){assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,output));}finally{image.recycle();}
    }
    @Test @Config(qualifiers="w320dp-h480dp-xhdpi") public void narrowChatLongTitleAndLargeFontStayWithinToolbar()throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();settle(service);
        service.remove(activity);Field serviceField=MainActivity.class.getDeclaredField("service");serviceField.setAccessible(true);serviceField.set(activity,null);
        try {
            invoke(activity,"open",String.class,"layout-peer");TextView title=(TextView)field(activity,"title"),subtitle=(TextView)field(activity,"subtitle");
            title.setText("这是非常长的联系人昵称👩🏽‍💻".repeat(12));subtitle.setText("在线 · "+"部门".repeat(50));
            // 在真实原生 View 上施加等效的大字号，避免把宿主字体配置当作真机系统设置。
            title.setTextSize(36);subtitle.setTextSize(22);
            EditText input=(EditText)field(activity,"editor");input.setText("👨‍👩‍👧‍👦 超长输入与颜文字 (๑•̀ㅂ•́)و✧");input.setTextSize(28);
            LanNode.Message message=new LanNode.Message();message.number=1;message.time=1;message.text="没有空格的很长路径".repeat(50)+"\n"+"A".repeat(300);message.state="已送达";message.outgoing=true;
            Method render=MainActivity.class.getDeclaredMethod("renderMessages",java.util.List.class);render.setAccessible(true);render.invoke(activity,Collections.singletonList(message));
            View root=(View)field(activity,"root");measure(root,640,960,true);View toolbar=(View)field(activity,"toolbar");
            assertEquals(1,title.getLineCount());assertEquals(1,subtitle.getLineCount());
            int titleTop=((View)title.getParent()).getTop()+title.getTop(),subtitleBottom=((View)subtitle.getParent()).getTop()+subtitle.getBottom();
            assertTrue(titleTop>=0);assertTrue(subtitleBottom<=toolbar.getHeight());
            for(View child:descendants(toolbar))if(child.getParent() instanceof ViewGroup){ViewGroup parent=(ViewGroup)child.getParent();assertTrue("标题栏横向越界",child.getLeft()>=0&&child.getRight()<=parent.getWidth());}
            View send=(View)field(activity,"sendButton");assertTrue(send.getRight()<=((View)send.getParent()).getWidth());assertTrue(send.getHeight()>0);
            snapshotView(root,"android-layout-narrow-large-font");
            input.setText("大字号多行输入\n".repeat(6));root.setPadding(0,0,0,400);measure(root,640,960,true);measure(root,640,960,true);
            int sendBottom=send.getBottom();View parent=(View)send.getParent();while(parent!=root){sendBottom+=parent.getTop()-parent.getScrollY();parent=(View)parent.getParent();}
            assertTrue("键盘占位后发送按钮落入屏外",sendBottom<=root.getHeight()-root.getPaddingBottom());
            View composer=(View)input.getParent();int bottom=composer.getBottom();parent=(View)composer.getParent();while(parent!=root){bottom+=parent.getTop()-parent.getScrollY();parent=(View)parent.getParent();}
            assertTrue("键盘占位后输入框容器被裁剪："+bottom,bottom<=root.getHeight()-root.getPaddingBottom());snapshotView(root,"android-layout-keyboard-reserved");
        }finally{ac.pause().stop().destroy();sc.destroy();}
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
    private static void dialogScreenshot(android.app.Dialog dialog,String name) throws Exception {
        View view=dialog.getWindow().getDecorView(); view.measure(View.MeasureSpec.makeMeasureSpec(786,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(1704,View.MeasureSpec.AT_MOST));
        int height=view.getMeasuredHeight(); view.layout(0,0,786,height); Bitmap bitmap=Bitmap.createBitmap(786,height,Bitmap.Config.ARGB_8888); view.draw(new Canvas(bitmap));
        try(OutputStream stream=new FileOutputStream(new File(System.getProperty("feiq.previewDir"),name+".png"))) { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,stream)); } bitmap.recycle();
    }
    @Test public void nativeUiHistoryDraftsAndFileActions() throws Exception {
        ServiceController<ChatService> serviceController=Robolectric.buildService(ChatService.class).create(); ChatService service=serviceController.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> activityController=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible(); MainActivity activity=activityController.get();
        try {
            settle(service);
            screenshot(activity,"android-empty");
            LanNode.Peer a=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"test-windows","Windows","设计讨论","界面测试");
            LanNode.Peer b=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32426"),"test-android","Android","开发联调","界面测试");
            ExecutorService io=(ExecutorService)field(service,"io"); ChatStore store=(ChatStore)field(service,"store");
            io.submit(()->{
                LanNode.Message incoming=new LanNode.Message(); incoming.number=1; incoming.time=1791285000000L; incoming.text="新的界面看起来清爽多了。\n我们把资料直接发到局域网吧。"; incoming.state="已收到"; store.message(a,incoming,false,false);
                LanNode.Message outgoing=new LanNode.Message(); outgoing.number=2; outgoing.time=incoming.time+60000; outgoing.outgoing=true; outgoing.text="收到，蓝白气泡和文件收发都保留。"; outgoing.state="已送达"; store.message(a,outgoing,false,true);
                LanNode.Message file=new LanNode.Message(); file.number=3; file.time=outgoing.time+60000; file.text="这份说明给你。"; file.state="已收到"; file.files=Collections.singletonList(new Protocol.Attachment(0,"界面说明.pdf",24000,0)); store.message(a,file,false,false);
                LanNode.Message second=new LanNode.Message(); second.number=4; second.time=incoming.time-60000; second.text="联调完成后再做设备验收。"; second.state="已收到"; store.message(b,second,false,false);
            }).get(5,TimeUnit.SECONDS);
            service.active(a.id()); settle(service); service.active(""); assertEquals(2,service.conversations().size());
            screenshot(activity,"android-conversations");
            EditText search=(EditText)field(activity,"search"); search.setText("开发"); assertEquals(1,((ListView)field(activity,"list")).getCount()); search.setText("");
            invoke(activity,"open",String.class,a.id()); settle(service); screenshot(activity,"android-chat");
            assertEquals(3,store.history(a.id()).size());
            EditText editor=(EditText)field(activity,"editor"); editor.setText("这份草稿只属于设计讨论");
            invoke(activity,"open",String.class,""); settle(service); invoke(activity,"open",String.class,b.id()); settle(service);
            assertEquals("",((EditText)field(activity,"editor")).getText().toString());
            invoke(activity,"open",String.class,a.id()); settle(service); assertEquals("这份草稿只属于设计讨论",((EditText)field(activity,"editor")).getText().toString());
            assertEquals(0,service.conversations().stream().filter(c->c.peer.id().equals(a.id())).findFirst().get().unread);
            Method settings=MainActivity.class.getDeclaredMethod("settings"); settings.setAccessible(true); settings.invoke(activity);
            android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog(); assertNotNull(dialog); assertTrue(dialog.isShowing()); dialogScreenshot(dialog,"android-settings"); ScrollView settingsScroll=findScroller(dialog.getWindow().getDecorView()); assertNotNull(settingsScroll); clickDialogButton("外观");measure(settingsScroll,786,800,false);settingsScroll.scrollTo(0,settingsScroll.getChildAt(0).getHeight()); assertTrue(settingsScroll.getScrollY()>0); clickDialogButton("文件");dialogScreenshot(dialog,"android-settings-files"); dialog.dismiss();
            android.os.Bundle saved=new android.os.Bundle(); activityController.saveInstanceState(saved).pause().stop().destroy(); settle(service);
            activityController=Robolectric.buildActivity(MainActivity.class).create(saved).start().resume().visible(); activity=activityController.get(); settle(service);
            assertEquals("这份草稿只属于设计讨论",((EditText)field(activity,"editor")).getText().toString());
            TextView restoredAvatar=(TextView)field(activity,"chatAvatar");assertEquals("",restoredAvatar.getText().toString());
            assertEquals(EmojiAvatars.get(activity).index(a.id()),((AvatarDrawable)restoredAvatar.getBackground()).avatarIndex());
            assertTrue(restoredAvatar.getContentDescription().toString().startsWith("设计讨论"));
        } finally { activityController.pause().stop().destroy(); serviceController.destroy(); }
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
    private static void clickDialogButton(String label) {
        android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();Button button=(Button)descendants(dialog.getWindow().getDecorView()).stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals(label)).findFirst().get();button.performClick();
    }
    @Test public void conversationMenuEditsPinsRemovesAndRestoresWithoutLosingHistory() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();
        try {
            settle(service);LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"managed","host","对方昵称","");LanNode.Message m=new LanNode.Message();m.number=1;m.time=1;m.text="保留的会话";m.state="已收到";service.incoming(peer,m,false);settle(service);
            invoke(activity,"open",String.class,peer.id());settle(service);
            for(boolean dark:new boolean[]{false,true}) {
                activity.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",dark).putBoolean("follow_system_theme",false).commit();
                invoke(activity,"open",String.class,peer.id());settle(service);
                View page=(View)field(activity,"root");measure(page,640,1280,true);
                LinearLayout toolbar=(LinearLayout)field(activity,"toolbar");
                View transfers=descendants(toolbar).stream().filter(v->"传输任务".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().orElseThrow();
                View history=descendants(toolbar).stream().filter(v->"聊天记录".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().orElseThrow();
                assertEquals(toolbar.indexOfChild(transfers)+1,toolbar.indexOfChild(history));assertTrue(history.getWidth()>=activity.dp(48));
                assertEquals("history",field(history,"kind"));
                assertFalse(((TextView)field(activity,"subtitle")).getText().toString().contains("127.0.0.1"));
                snapshotView(page,"chat-toolbar-"+dark);
                ((View)field(activity,"chatAvatar")).performClick();Dialog profile=org.robolectric.shadows.ShadowDialog.getLatestDialog();
                assertTrue(descendants(profile.getWindow().getDecorView()).stream().anyMatch(v->v instanceof TextView&&((TextView)v).getText().toString().equals("127.0.0.1:32425")));profile.dismiss();
                invoke(activity,"conversationMenu",ChatStore.Conversation.class,service.conversations().get(0));Dialog menu=org.robolectric.shadows.ShadowDialog.getLatestDialog();
                List<String> actions=new ArrayList<>();for(View view:descendants(menu.getWindow().getDecorView()))if(view instanceof Button)actions.add(((Button)view).getText().toString());
                assertEquals("设置备注",actions.get(0));assertEquals("置顶会话",actions.get(1));assertFalse(actions.contains("聊天记录"));dialogScreenshot(menu,"chat-menu-"+dark);menu.dismiss();
            }
            invoke(activity,"conversationMenu",ChatStore.Conversation.class,service.conversations().get(0));clickDialogButton("设置备注");android.app.Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();EditText note=(EditText)descendants(dialog.getWindow().getDecorView()).stream().filter(v->v instanceof EditText).findFirst().get();note.setText("产品负责人");clickDialogButton("保存");settle(service);assertEquals("产品负责人",service.conversations().get(0).displayName());
            invoke(activity,"conversationMenu",ChatStore.Conversation.class,service.conversations().get(0));clickDialogButton("置顶会话");settle(service);assertTrue(service.conversations().get(0).pinned);
            invoke(activity,"conversationMenu",ChatStore.Conversation.class,service.conversations().get(0));clickDialogButton("取消置顶");settle(service);assertFalse(service.conversations().get(0).pinned);
            invoke(activity,"conversationMenu",ChatStore.Conversation.class,service.conversations().get(0));clickDialogButton("删除联系人");clickDialogButton("确认删除");settle(service);assertTrue(service.conversations().isEmpty());assertEquals(1,service.hiddenConversations().size());
            ChatStore store=(ChatStore)field(service,"store");ExecutorService io=(ExecutorService)field(service,"io");assertEquals(1,(int)io.submit(()->store.history(peer.id()).size()).get());
            service.removeConversation(peer.id(),false,false,success->{});settle(service);invoke(activity,"open",String.class,peer.id());settle(service);assertEquals("产品负责人",((TextView)field(activity,"title")).getText().toString());
            invoke(activity,"conversationMenu",ChatStore.Conversation.class,service.conversations().get(0));clickDialogButton("删除联系人");dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();Switch clear=(Switch)descendants(dialog.getWindow().getDecorView()).stream().filter(v->v instanceof Switch).findFirst().get();clear.setChecked(true);clickDialogButton("确认删除");settle(service);assertEquals(0,(int)io.submit(()->store.history(peer.id()).size()).get());assertEquals("",field(activity,"selected"));
        }finally{ac.pause().stop().destroy();sc.destroy();}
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
    @Test public void fileOpeningUsesMimeReadGrantChooserAndExplicitApkPermission() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();
        try {
            Method open=MainActivity.class.getDeclaredMethod("openFile",android.net.Uri.class,String.class,boolean.class);open.setAccessible(true);android.net.Uri uri=android.net.Uri.parse("content://org.feiqlight.android.received/test/照片.JPG");
            MediaPreview media=new MediaPreview(activity);View thumbnail=media.thumbnail(uri,"照片.JPG",200,()->{try{open.invoke(activity,uri,"照片.JPG",false);}catch(Exception e){throw new RuntimeException(e);}},()->{});thumbnail.performClick();media.close();Intent image=shadowOf(activity).getNextStartedActivity();assertEquals(Intent.ACTION_VIEW,image.getAction());assertEquals("image/jpeg",image.getType());assertEquals(uri,image.getData());assertNotNull(image.getClipData());assertTrue((image.getFlags()&Intent.FLAG_GRANT_READ_URI_PERMISSION)!=0);
            Method with=MainActivity.class.getDeclaredMethod("openFileWith",android.net.Uri.class,String.class,boolean.class,boolean.class);with.setAccessible(true);with.invoke(activity,uri,"资料.pdf",false,true);Intent chooser=shadowOf(activity).getNextStartedActivity();assertEquals(Intent.ACTION_CHOOSER,chooser.getAction());Intent nested=chooser.getParcelableExtra(Intent.EXTRA_INTENT);assertEquals("application/pdf",nested.getType());assertNotNull(nested.getClipData());
            open.invoke(activity,uri,"app.APK",false);assertNull(shadowOf(activity).getNextStartedActivity());clickDialogButton("前往系统设置");Intent permission=shadowOf(activity).getNextStartedActivity();assertEquals(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,permission.getAction());assertEquals("package:"+activity.getPackageName(),permission.getDataString());
            shadowOf(activity.getPackageManager()).setCanRequestPackageInstalls(true);open.invoke(activity,uri,"app.APK",false);Intent install=shadowOf(activity).getNextStartedActivity();assertEquals(Intent.ACTION_VIEW,install.getAction());assertEquals("application/vnd.android.package-archive",install.getType());assertNotNull(install.getClipData());
        }finally{ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void oldDatabaseMigratesContactMetadataWithoutLosingHistory() throws Exception {
        Context context=RuntimeEnvironment.getApplication();
        try(android.database.sqlite.SQLiteDatabase db=context.openOrCreateDatabase("chat.db",0,null)){
            db.execSQL("CREATE TABLE peers (id TEXT PRIMARY KEY,endpoint TEXT,login TEXT,host TEXT,name TEXT,grp TEXT,preview TEXT DEFAULT '',time INTEGER DEFAULT 0,unread INTEGER DEFAULT 0,utf8 INTEGER DEFAULT 0)");
            db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY,peer TEXT,packet INTEGER,outgoing INTEGER,time INTEGER,text TEXT,state TEXT,files TEXT,local_files TEXT DEFAULT '[]',UNIQUE(peer,packet,outgoing))");
            db.execSQL("INSERT INTO peers(id,endpoint,login,host,name,grp) VALUES('127.0.0.1:32425/old','127.0.0.1:32425','old','host','旧联系人','')");db.execSQL("INSERT INTO messages(peer,packet,outgoing,time,text,state,files) VALUES('127.0.0.1:32425/old',1,0,1,'升级前消息','已收到','')");db.setVersion(3);
        }
        try(ChatStore store=new ChatStore(context)){ChatStore.Conversation c=store.conversations().get(0);assertEquals("旧联系人",c.displayName());assertEquals("升级前消息",store.history(c.peer.id()).get(0).text);assertFalse(c.pinned);assertFalse(c.hidden);assertEquals(11,store.getReadableDatabase().getVersion());store.edit(c.peer.id(),"升级后备注",true);assertEquals("升级后备注",store.conversations().get(0).displayName());}
    }
    @Test public void conversationMetadataSurvivesDiscoveryAndClearDoesNotResurrectAck() throws Exception {
        Context context=RuntimeEnvironment.getApplication();
        try(ChatStore store=new ChatStore(context)) {
            LanNode.Peer a=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"a","host","对方昵称",""),b=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32426"),"b","host","其他人","");
            LanNode.Message m=new LanNode.Message();m.number=1;m.time=1000;m.text="保留的历史";m.state="等待确认";m.outgoing=true;store.message(a,m,false,false);
            LanNode.Message n=m.copy();n.number=2;n.time=2000;store.message(b,n,false,false);store.edit(a.id(),"我的备注",true);store.peer(a);
            ChatStore.Conversation c=store.conversations().get(0);assertEquals(a.id(),c.peer.id());assertEquals("我的备注",c.displayName());assertEquals("对方昵称",c.peer.name);assertTrue(c.pinned);
            new DraftStore(context).save(a.id(),"独立草稿");store.remove(a.id(),false,true);assertTrue(store.conversations().get(0).hidden);assertEquals(1,store.history(a.id()).size());
            store.remove(a.id(),true,true);m.state="已送达";assertFalse(store.message(a,m,true,false));assertTrue(store.history(a.id()).isEmpty());assertEquals(1,store.history(b.id()).size());assertEquals("独立草稿",new DraftStore(context).read(a.id()));
            LanNode.Message fresh=m.copy();fresh.number=3;fresh.time=3000;fresh.text="新消息";assertTrue(store.message(a,fresh,false,false));c=store.conversations().get(0);assertFalse(c.hidden);assertEquals("我的备注",c.displayName());
        }
        try(ChatStore reopened=new ChatStore(context)){assertEquals("我的备注",reopened.conversations().get(0).displayName());assertTrue(reopened.conversations().get(0).pinned);}
    }
    @Test public void webLinksOpenBrowsableIntentAndRejectNonWebSchemes() throws Exception {
        ActivityController<android.app.Activity> controller=Robolectric.buildActivity(android.app.Activity.class).setup();android.app.Activity context=controller.get();TextView view=new TextView(context);view.setText("看 https://example.com/a?q=1&x=2。和 www.example.org/path，(https://example.net/a(b))");MessageLinks.apply(view,0xff3390ec);
        android.text.Spanned text=(android.text.Spanned)view.getText();android.text.style.ClickableSpan[] spans=text.getSpans(0,text.length(),android.text.style.ClickableSpan.class);assertEquals(3,spans.length);
        spans[0].onClick(view);Intent intent=shadowOf(context).getNextStartedActivity();assertNotNull(intent);assertEquals(Intent.ACTION_VIEW,intent.getAction());assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE));assertEquals("https://example.com/a?q=1&x=2",intent.getDataString());
        String nested="https://example.org/条目（上）";
        view.setText("详情（"+nested+"）及（https://example.net/b）");MessageLinks.apply(view,0xff3390ec);
        text=(android.text.Spanned)view.getText();spans=text.getSpans(0,text.length(),android.text.style.ClickableSpan.class);
        assertEquals(2,spans.length);spans[0].onClick(view);
        assertEquals(nested,shadowOf(context).getNextStartedActivity().getDataString());
        spans[1].onClick(view);assertEquals("https://example.net/b",shadowOf(context).getNextStartedActivity().getDataString());
        assertNull(MessageLinks.normalize("javascript:alert(1)"));assertNull(MessageLinks.normalize("file:///data/private"));assertNull(MessageLinks.normalize("https://user:pass@example.com"));controller.pause().stop().destroy();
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
    @Test public void firstChatFrameAlreadyAtBottomAndHistoryRefreshKeepsViewport() throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create().start().resume().visible();MainActivity activity=ac.get();settle(service);service.remove(activity);Field source=MainActivity.class.getDeclaredField("service");source.setAccessible(true);source.set(activity,null);
        try {
            invoke(activity,"open",String.class,"scroll-regression");List<LanNode.Message> rows=new ArrayList<>();for(int i=0;i<35;i++){LanNode.Message m=new LanNode.Message();m.number=i;m.time=i+1;m.text="第 "+i+" 条历史消息 https://example.com/"+i;m.state="已收到";rows.add(m);}
            invoke(activity,"renderMessages",List.class,rows);View root=(View)field(activity,"root");measure(root,786,1704,true);ScrollView scroll=(ScrollView)field(activity,"scroll");scroll.getViewTreeObserver().dispatchOnPreDraw();assertTrue("首帧没有定位到底部",scroll.getScrollY()>0);assertEquals(scroll.getChildAt(0).getHeight()-scroll.getHeight(),scroll.getScrollY());
            scroll.scrollTo(0,170);rows.get(0).state="已送达";invoke(activity,"renderMessages",List.class,rows);measure(root,786,1704,true);scroll.getViewTreeObserver().dispatchOnPreDraw();assertEquals("ACK 抢走阅读位置",170,scroll.getScrollY());
            LanNode.Message incoming=new LanNode.Message();incoming.number=99;incoming.time=99;incoming.text="刚收到";incoming.state="已收到";rows.add(incoming);invoke(activity,"renderMessages",List.class,rows);measure(root,786,1704,true);scroll.getViewTreeObserver().dispatchOnPreDraw();assertEquals("入站消息抢走阅读位置",170,scroll.getScrollY());
            incoming.outgoing=true;incoming.number=100;invoke(activity,"renderMessages",List.class,rows);measure(root,786,1704,true);scroll.getViewTreeObserver().dispatchOnPreDraw();assertEquals(scroll.getChildAt(0).getHeight()-scroll.getHeight(),scroll.getScrollY());screenshot(activity,"android-conversation-links");
            invoke(activity,"open",String.class,"");scroll.getViewTreeObserver().dispatchOnPreDraw();assertEquals("",field(activity,"selected"));
        }finally{ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void sqliteDeliveryUpsertAndPendingRecovery() throws Exception {
        Context context=RuntimeEnvironment.getApplication(); ChatStore store=new ChatStore(context);
        try {
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"test","host","节点","部门");
            LanNode.Message m=new LanNode.Message(); m.number=7; m.time=1; m.text="同一条记录"; m.outgoing=true; m.state="等待确认"; store.message(peer,m,false,false);
            store.recoverPending(); assertEquals("上次退出，未确认送达",store.history(peer.id()).get(0).state);
            m.state="已送达"; store.message(peer,m,true,false); assertEquals(1,store.history(peer.id()).size()); assertEquals("已送达",store.history(peer.id()).get(0).state);
        } finally { store.close(); }
    }
    @Test public void ackKeepsSameMillisecondMessageOrder()throws Exception {
        try(ChatStore store=new ChatStore(RuntimeEnvironment.getApplication())) {
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"order","host","排序测试","");
            LanNode.Message first=new LanNode.Message();first.number=1;first.time=1000;first.text="第一条";first.state="等待确认";first.outgoing=true;
            LanNode.Message second=first.copy();second.number=2;second.text="第二条";
            store.message(peer,first,false,true);store.message(peer,second,false,true);first.state="已送达";store.message(peer,first,true,true);
            List<LanNode.Message> history=store.history(peer.id());assertEquals(2,history.size());assertEquals("ACK 不得改变同毫秒消息的相对顺序",1,history.get(0).number);assertEquals(2,history.get(1).number);
        }
    }
    @Test public void duplicateStoredMessageDoesNotInflateUnreadOrRegressPreview()throws Exception {
        try(ChatStore store=new ChatStore(RuntimeEnvironment.getApplication())) {
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"dedup","host","去重测试","");
            LanNode.Message first=new LanNode.Message();first.number=1;first.time=1000;first.text="旧消息";first.state="已收到";
            LanNode.Message second=first.copy();second.number=2;second.time=1001;second.text="新消息";
            store.message(peer,first,false,false);store.message(peer,second,false,false);LanNode.Message duplicate=first.copy();first.state="已拒绝";store.message(peer,first,true,false);store.message(peer,duplicate,false,false);
            ChatStore.Conversation conversation=store.conversations().get(0);assertEquals("重复入库增加了未读",2,conversation.unread);assertEquals("新消息",conversation.preview);assertEquals(1001,conversation.time);assertEquals(2,store.history(peer.id()).size());
            assertEquals("重复包回滚了已处理状态","已拒绝",store.history(peer.id()).get(0).state);
        }
    }
    @Test public void legacyLongUnicodeAttachmentRemainsInHistory()throws Exception {
        try(ChatStore store=new ChatStore(RuntimeEnvironment.getApplication())) {
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"legacy-file","host","旧附件","");
            String name="中".repeat(100)+".png";LanNode.Message m=new LanNode.Message();m.number=1;m.time=1000;m.text="旧版附件";m.state="已收到";m.files=Arrays.asList(new Protocol.Attachment(0,name,16,1),new Protocol.Attachment(1,"../unsafe.txt",1,1));
            assertTrue("新网络邀请不应放宽名称字节限制",Protocol.parseFiles(Protocol.files(m.files)).isEmpty());store.message(peer,m,false,true);
            List<Protocol.Attachment> files=store.history(peer.id()).get(0).files;assertEquals("升级后旧历史附件被过滤丢失",1,files.size());assertEquals(name,files.get(0).name);
        }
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
                assertEquals(blend.invoke(null,(Integer)field(activity,"BLUE"),(Integer)field(activity,"SURFACE"),dark?.42f:.15f),field(activity,"OUTGOING"));
            }
            activity.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",false).putString("accent","blue").apply();apply.invoke(activity);
            LanNode.Message message=new LanNode.Message();message.text="原文 😊\n不要改写";LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"),"ui","host","来源","测试");
            Method actions=MainActivity.class.getDeclaredMethod("messageActions",LanNode.Message.class,LanNode.Peer.class);actions.setAccessible(true);actions.invoke(activity,message,peer);popup=(PopupWindow)field(activity,"messageActionPopup");
            java.util.List<View> views=descendants(popup.getContentView());assertTrue(views.stream().anyMatch(v->v instanceof Button&&((Button)v).getText().toString().equals("转发")));
            measure(popup.getContentView(),popup.getWidth(),popup.getHeight(),true);snapshotView(popup.getContentView(),"android-unified-message-actions");Button copy=(Button)views.stream().filter(v->v instanceof Button&&((Button)v).getText().toString().equals("复制")).findFirst().get();copy.performClick();
            assertEquals(message.text,activity.getSystemService(ClipboardManager.class).getPrimaryClip().getItemAt(0).getText().toString());assertFalse(popup.isShowing());
        }finally{if(popup!=null)popup.dismiss();ac.pause().stop().destroy();sc.destroy();}
    }
    @Test public void migratesLegacyPeerEncodingWithoutDroppingData() throws Exception {
        Context context=RuntimeEnvironment.getApplication(); context.deleteDatabase("chat.db");
        try(android.database.sqlite.SQLiteDatabase old=context.openOrCreateDatabase("chat.db",Context.MODE_PRIVATE,null)) {
            old.execSQL("CREATE TABLE peers (id TEXT PRIMARY KEY, endpoint TEXT, login TEXT, host TEXT, name TEXT, grp TEXT, preview TEXT DEFAULT '', time INTEGER DEFAULT 0, unread INTEGER DEFAULT 0)");
            // 使用完整的旧版结构，同时验证新增本机附件列不损坏旧历史。
            old.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY, peer TEXT, packet INTEGER, outgoing INTEGER, time INTEGER, text TEXT, state TEXT, files TEXT, UNIQUE(peer,packet,outgoing))");
            old.execSQL("INSERT INTO messages(peer,packet,outgoing,time,text,state,files) VALUES('legacy',1,1,1,'旧消息','已送达','')");
            old.execSQL("INSERT INTO peers(id,endpoint,login,host,name,grp) VALUES('127.0.0.1:32425/peer','127.0.0.1:32425','peer','host','旧联系人','部门')"); old.setVersion(1);
        }
        try(ChatStore store=new ChatStore(context)) { assertEquals(1,store.conversations().size()); LanNode.Peer peer=store.conversations().get(0).peer; assertFalse(peer.utf8); peer.utf8=true; store.peer(peer); assertTrue(store.conversations().get(0).peer.utf8); assertEquals("旧消息",store.history("legacy").get(0).text);assertTrue(store.history("legacy").get(0).localPaths.isEmpty()); }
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
}
