package org.feiqlight.android;

import android.app.Dialog;
import android.content.*;
import android.net.Uri;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.view.*;
import android.widget.*;
import org.json.*;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.android.controller.*;
import java.io.*;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public class HistoryArchiveTest {
    private static void waitFor(BooleanSupplier done)throws Exception {long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);while(!done.getAsBoolean()&&System.nanoTime()<end){Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40));Thread.sleep(10);}assertTrue("等待历史操作超时",done.getAsBoolean());}
    private static LanNode.Peer peer(String name)throws Exception {LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:31245"),name,"host",name,"");peer.deviceId=(name.equals("first")?"1":"2").repeat(32);peer.avatar="builtin:5";return peer;}
    private static LanNode.Message message(long id,String body){LanNode.Message message=new LanNode.Message();message.number=id;message.time=1700000000000L+id;message.text=body;message.state="已收到";return message;}
    @Test public void emptyImportDoesNotCreateContactAndAssociationPreservesOriginalIdsAndReplies()throws Exception {
        Context context=RuntimeEnvironment.getApplication();LanNode.Peer old=peer("first"),current=peer("second");
        try(ChatStore store=new ChatStore(context)){
            JSONObject empty=new JSONObject().put("format",1).put("contacts",new JSONArray().put(new JSONObject().put("id",old.id()).put("name","空联系人").put("messages",new JSONArray())));
            assertThrows(IOException.class,()->HistoryArchive.importSelected(store,empty,Collections.singleton(old.id())));assertNull(store.findPeer(old.id()));
            LanNode.Message first=message(7,"旧消息"),reply=message(8,"引用旧消息");reply.outgoing=true;reply.replyPacket=7;reply.replyOutgoing=false;
            first.files.add(new Protocol.Attachment(3,"旧附件.txt",5,0));store.message(old,first,false,true);store.message(old,reply,false,true);store.message(current,message(7,"新设备同号消息"),false,true);
            ChatStore.Conversation target=store.backupConversations().stream().filter(item->item.peer.id().equals(current.id())).findFirst().orElseThrow();
            assertEquals(2,HistoryArchive.associate(store,old.id(),target));assertEquals(2,store.history(old.id()).size());assertEquals(3,store.history(current.id()).size());
            assertEquals("新设备同号消息",store.findMessage(current.id(),7,false).text);
            LanNode.Message imported=store.history(current.id()).stream().filter(item->item.text.equals("旧消息")).findFirst().orElseThrow(),reference=store.history(current.id()).stream().filter(item->item.text.equals("引用旧消息")).findFirst().orElseThrow();
            assertNotEquals(7,imported.number);assertEquals(imported.number,reference.replyPacket);assertEquals("已导入记录",imported.state);assertTrue(imported.localPaths.isEmpty());assertNull(imported.files.get(0).sha256);
            assertEquals(0,HistoryArchive.associate(store,old.id(),target));store.deleteMessages(current.id(),Collections.singletonList(imported));assertEquals(0,HistoryArchive.associate(store,old.id(),target));assertNull(store.findMessage(current.id(),imported.number,false));
        }
    }
    @Test public void encryptedSelectionImportIsAtomicDeduplicatedAndPreservesDeletion()throws Exception {
        Context context=RuntimeEnvironment.getApplication();LanNode.Peer first=peer("first"),second=peer("second");JSONObject exported;
        try(ChatStore source=new ChatStore(context)) {
            source.message(first,message(1,"中文 English 😀\n".repeat(500)),false,true);source.message(second,message(2,"另一联系人"),false,true);
            LanNode.Message file=message(3,"附件正文");file.files.add(new Protocol.Attachment(7,"附件.txt",21,1));source.message(first,file,false,true);
            exported=HistoryArchive.export(source,null);byte[] encoded=HistoryArchive.encode(exported);assertTrue(encoded.length<3000);assertFalse(Arrays.equals(encoded,HistoryArchive.encode(exported)));
            assertEquals(2,HistoryArchive.decode(encoded).getJSONArray("contacts").length());encoded[45]^=1;assertThrows(IOException.class,()->HistoryArchive.decode(encoded));
        }
        assertTrue(context.deleteDatabase("chat.db"));
        try(ChatStore store=new ChatStore(context)) {
            Set<String> selected=Collections.singleton(first.id());assertEquals(2,HistoryArchive.importSelected(store,exported,selected));assertNull(store.findPeer(second.id()));assertEquals(0,HistoryArchive.importSelected(store,exported,selected));
            LanNode.Message file=store.findMessage(first.id(),3,false);assertEquals("已导入记录",file.state);assertNull(file.files.get(0).sha256);assertEquals("已导入记录",store.transfer(ChatService.fileKey(first.id(),3,7,false)).state);
            store.deleteMessages(first.id(),Collections.singletonList(store.findMessage(first.id(),1,false)));assertEquals(0,HistoryArchive.importSelected(store,exported,selected));assertNull(store.findMessage(first.id(),1,false));
            JSONObject broken=new JSONObject(exported.toString());broken.getJSONArray("contacts").getJSONObject(0).getJSONArray("messages").getJSONObject(0).put("time",-1);assertThrows(IOException.class,()->HistoryArchive.importSelected(store,broken,selected));assertEquals(1,store.history(first.id()).size());
        }
    }
    @Test public void directoryMigrationVerifiesWritesAndKeepsOriginalOnFailure()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();FileFeaturesTest.Docs docs=FileFeaturesTest.provider(service);
        Uri tree=DocumentsContract.buildTreeDocumentUri("feiq.documents","root");int flags=Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        try {
            LanNode.Peer peer=peer("first");service.io.submit(()->service.store.message(peer,message(1,"迁移内容"),false,true)).get();List<String> results=new CopyOnWriteArrayList<>();
            service.historyMirror.migrate(tree,flags,results::add);waitFor(()->results.size()==1);assertEquals(results.toString(),tree.toString(),service.historyMirror.location());
            String current=service.getSharedPreferences("history_storage",0).getString("current","");File original=docs.files.get(DocumentsContract.getDocumentId(Uri.parse(current)));byte[] before=Files.readAllBytes(original.toPath());assertEquals("迁移内容",HistoryArchive.decode(before).getJSONArray("contacts").getJSONObject(0).getJSONArray("messages").getJSONObject(0).getString("text"));
            docs.failOpen=true;service.historyMirror.migrate(tree,flags,results::add);waitFor(()->results.size()==2);assertEquals(current,service.getSharedPreferences("history_storage",0).getString("current",""));assertArrayEquals(before,Files.readAllBytes(original.toPath()));
            docs.failOpen=false;docs.reuse=true;service.historyMirror.migrate(tree,flags,results::add);waitFor(()->results.size()==3);assertTrue(results.get(2).contains("已有文件"));assertArrayEquals(before,Files.readAllBytes(original.toPath()));
            docs.reuse=false;docs.corruptRead=true;service.historyMirror.migrate(tree,flags,results::add);waitFor(()->results.size()==4);assertEquals(current,service.getSharedPreferences("history_storage",0).getString("current",""));assertArrayEquals(before,Files.readAllBytes(original.toPath()));
            docs.corruptRead=false;service.historyMirror.useInternal(results::add);waitFor(()->results.size()==5);assertTrue(service.historyMirror.location().isEmpty());assertTrue(original.isFile());
        }finally{docs.failOpen=false;docs.corruptRead=false;docs.reuse=false;controller.destroy();}
    }
    private static List<View> views(View root){List<View> found=new ArrayList<>();found.add(root);if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++)found.addAll(views(((ViewGroup)root).getChildAt(i)));return found;}
    private static Button button(Dialog dialog,String label){return (Button)views(dialog.getWindow().getDecorView()).stream().filter(view->view instanceof Button&&label.contentEquals(((Button)view).getText())).findFirst().orElseThrow();}
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void avatarSelectionSupportsOneManyAllAndEmptyInBothThemes()throws Exception {
        Context context=RuntimeEnvironment.getApplication();
        ServiceController<ChatService> serviceController=Robolectric.buildService(ChatService.class).create();ChatService service=serviceController.get();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        try {
        for(boolean dark:new boolean[]{false,true}) {
            context.getSharedPreferences("settings",0).edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).putBoolean("dark_mode",dark).commit();
            try(ActivityController<MainActivity> controller=Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity=controller.get();HistoryStorageUi ui=new HistoryStorageUi(activity);JSONArray contacts=new JSONArray();
                contacts.put(new JSONObject().put("id","a").put("name","中文 English 😀 较长的联系人名称").put("avatar","builtin:5").put("messages",new JSONArray().put(new JSONObject())));contacts.put(new JSONObject().put("id","b").put("name","另一联系人").put("avatar","builtin:7").put("messages",new JSONArray().put(new JSONObject())));
                java.util.concurrent.atomic.AtomicReference<Set<String>> picked=new java.util.concurrent.atomic.AtomicReference<>();ui.select(contacts,true,picked::set);Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();
                button(dialog,"全不选").performClick();ListView list=(ListView)views(dialog.getWindow().getDecorView()).stream().filter(view->view instanceof ListView).findFirst().orElseThrow();View row=list.getAdapter().getView(0,null,list);((CheckBox)((ViewGroup)row).getChildAt(1)).setChecked(true);button(dialog,"导入所选").performClick();assertEquals(Collections.singleton("a"),picked.get());
                ui.select(contacts,false,picked::set);dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();button(dialog,"全不选").performClick();button(dialog,"全选").performClick();
                Shadows.shadowOf(Looper.getMainLooper()).idle();View decor=dialog.getWindow().getDecorView();decor.measure(View.MeasureSpec.makeMeasureSpec(720,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(1450,View.MeasureSpec.EXACTLY));decor.layout(0,0,720,1450);
                android.graphics.Bitmap bitmap=android.graphics.Bitmap.createBitmap(720,1450,android.graphics.Bitmap.Config.ARGB_8888);decor.draw(new android.graphics.Canvas(bitmap));File folder=new File(System.getProperty("feiq.previewDir"));assertTrue(folder.isDirectory()||folder.mkdirs());try(OutputStream output=new FileOutputStream(new File(folder,"history-contacts-"+(dark?"dark":"light")+".png"))){bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,output);}bitmap.recycle();
                button(dialog,"导出所选").performClick();assertEquals(new HashSet<>(Arrays.asList("a","b")),picked.get());ui.select(new JSONArray(),false,picked::set);org.robolectric.shadows.ShadowDialog.getLatestDialog().dismiss();
                picked.set(null);ui.select(new JSONArray().put(new JSONObject().put("id","empty").put("messages",new JSONArray())),true,picked::set);assertNull(picked.get());assertEquals("备份中没有可导入的聊天记录",org.robolectric.shadows.ShadowToast.getTextOfLatestToast());
            }
        }
        }finally{serviceController.destroy();}
    }
}
