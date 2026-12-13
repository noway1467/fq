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
    @Test public void backupAndRecoveryContractMatchesWindows() throws Exception {
        java.nio.file.Path dir = new File("").getAbsoluteFile().toPath();
        while (dir != null && !Files.isRegularFile(dir.resolve("tests/incoming-batch-vectors.json"))) {
            dir = dir.getParent();
        }
        assertNotNull(dir);
        byte[] raw = Files.readAllBytes(dir.resolve("tests/incoming-batch-vectors.json"));
        JSONObject root = new JSONObject(new String(raw, java.nio.charset.StandardCharsets.UTF_8));
        JSONObject history = root.getJSONObject("history");
        assertEquals(history.getString("export"), HistoryStorageUi.EXPORT_LABEL);
        assertEquals(history.getString("protectedExport"), HistoryStorageUi.PROTECTED_LABEL);
        assertEquals(history.getString("import"), HistoryStorageUi.IMPORT_LABEL);
        assertEquals(history.getString("merge"), HistoryStorageUi.MERGE_HINT);
        assertEquals(history.getString("password"), HistoryCipher.PASSWORD_HINT);
        assertEquals(history.getString("invalid"), HistoryCipher.INVALID_BACKUP);
        JSONObject recovery = root.getJSONObject("recovery");
        assertEquals(recovery.getInt("maxAttempts"), ReceiveRetry.MAX_ATTEMPTS);
        JSONArray delays = recovery.getJSONArray("delaysMs");
        for (int i = 0; i < delays.length(); i++) assertEquals(delays.getInt(i), ReceiveRetry.delayMillis(i + 1));
        SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0);
        JSONArray limits = recovery.getJSONArray("limits");
        for (int i = 0; i < limits.length(); i++) {
            JSONArray limit = limits.getJSONArray(i);
            prefs.edit().putInt("download_limit_kib", limit.getInt(0))
                    .putInt("concurrent_receive_limit", limit.getInt(0)).commit();
            assertEquals(limit.getInt(1), ServiceConnectionHost.downloadLimit(prefs));
            assertEquals(limit.getInt(2), ChatService.concurrentReceiveLimit(prefs));
        }
    }
    @Test public void protectedArchiveRejectsWrongPasswordAndRollsBackFailedMerge() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        LanNode.Peer peer = peer("first");
        String password = "跨端恢复🔑 test 42";
        byte[] bytes;
        try (ChatStore store = new ChatStore(context)) {
            store.message(peer, message(1, "备份记录"), false, true);
            store.message(peer, message(2, "第二条"), false, true);
            JSONObject bundle = HistoryArchive.export(store, null);
            bytes = HistoryArchive.encode(bundle, password);
            assertThrows(IOException.class, () -> HistoryArchive.encode(bundle, "        "));
            assertThrows(IOException.class, () -> HistoryArchive.encode(bundle, "short"));
        }
        assertTrue(context.deleteDatabase("chat.db"));
        Set<String> selected = Collections.singleton(peer.id());
        try (ChatStore store = new ChatStore(context)) {
            store.message(peer, message(3, "本机"), false, true);
            assertThrows(IOException.class, () -> HistoryArchive.readStream(context,
                    new ByteArrayInputStream(bytes), "incorrect password"));
            try (HistoryArchive.Backup backup = HistoryArchive.readStream(context,
                    new ByteArrayInputStream(bytes), password)) {
                store.getWritableDatabase().execSQL("CREATE TRIGGER fail_merge BEFORE INSERT ON messages "
                        + "WHEN NEW.packet=2 BEGIN SELECT RAISE(ABORT, 'injected'); END");
                assertThrows(IOException.class, () -> HistoryArchive.importSelected(store, backup, selected));
                assertEquals(1, store.history(peer.id()).size());
                assertEquals("本机", store.findMessage(peer.id(), 3, false).text);
                store.getWritableDatabase().execSQL("DROP TRIGGER fail_merge");
                assertEquals(2, HistoryArchive.importSelected(store, backup, selected));
                assertEquals(0, HistoryArchive.importSelected(store, backup, selected));
            }
        }
    }
    @Test public void importRejectedAfterServiceStopCleansStagingAndResetsUi()throws Exception {
        Context context=RuntimeEnvironment.getApplication();context.getSharedPreferences("settings",0).edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).commit();
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        try(ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity host=ac.get();host.service=service;FileFeaturesTest.Docs docs=FileFeaturesTest.provider(context);LanNode.Peer peer=peer("first");
            byte[] bytes=service.io.submit(()->{service.store.message(peer,message(1,"待导入"),false,true);return HistoryArchive.encode(HistoryArchive.export(service.store,null));}).get();
            String document=docs.createDocument("root","application/octet-stream","backup.fqh");Files.write(docs.files.get(document).toPath(),bytes);Uri uri=DocumentsContract.buildDocumentUriUsingTree(DocumentsContract.buildTreeDocumentUri("feiq.documents","root"),document);
            HistoryStorageUi ui=new HistoryStorageUi(host);ui.result(HistoryStorageUi.IMPORT,android.app.Activity.RESULT_OK,new Intent().setData(uri));
            java.lang.reflect.Field pending=HistoryStorageUi.class.getDeclaredField("pendingImport");pending.setAccessible(true);waitFor(()->{try{return pending.get(ui)!=null;}catch(IllegalAccessException error){throw new AssertionError(error);}});
            HistoryArchive.Backup staged=(HistoryArchive.Backup)pending.get(ui);org.robolectric.shadows.ShadowDialog.getLatestDialog().dismiss();Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse("关闭选择窗未清理临时库",staged.path.exists());assertNull(pending.get(ui));
            ui.result(HistoryStorageUi.IMPORT,android.app.Activity.RESULT_OK,new Intent().setData(uri));waitFor(()->{try{return pending.get(ui)!=null;}catch(IllegalAccessException error){throw new AssertionError(error);}});
            staged=(HistoryArchive.Backup)pending.get(ui);service.stopped=true;button(org.robolectric.shadows.ShadowDialog.getLatestDialog(),"导入所选").performClick();
            assertFalse(staged.path.exists());java.lang.reflect.Field busy=HistoryStorageUi.class.getDeclaredField("busy");busy.setAccessible(true);assertFalse(busy.getBoolean(ui));assertNull(pending.get(ui));ui.close();
        }finally{sc.destroy();}
    }
    @Test public void streamedImportClosesFailedInputAndCancellationRollsBack()throws Exception {
        Context context=RuntimeEnvironment.getApplication();LanNode.Peer peer=peer("first");byte[] encoded;
        try(ChatStore source=new ChatStore(context)) {
            for(int i=1;i<=8;i++)source.message(peer,message(i,"取消导入"),false,true);
            encoded=HistoryArchive.encode(HistoryArchive.export(source,null));
        }
        assertTrue(context.deleteDatabase("chat.db"));
        Set<String> before=new HashSet<>(Arrays.asList(Objects.requireNonNull(context.getCacheDir().list())));
        InputStream brokenClose=new ByteArrayInputStream(encoded){public void close()throws IOException{throw new IOException("模拟提供方关闭失败");}};
        assertThrows(IOException.class,()->HistoryArchive.readStream(context,brokenClose));
        assertEquals(before,new HashSet<>(Arrays.asList(Objects.requireNonNull(context.getCacheDir().list()))));
        try(HistoryArchive.Backup staged=HistoryArchive.readStream(context,new ByteArrayInputStream(encoded));ChatStore target=new ChatStore(context)) {
            java.util.concurrent.atomic.AtomicInteger checks=new java.util.concurrent.atomic.AtomicInteger();
            assertThrows(IOException.class,()->HistoryArchive.importSelected(target,staged,Collections.singleton(peer.id()),()->checks.incrementAndGet()<5));
            assertNull(target.findPeer(peer.id()));assertTrue(target.history(peer.id()).isEmpty());
        }
    }
    @Test public void slowMirrorKeepsOnlyOneQueuedSaveAndCloseIsIdempotent()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();FileFeaturesTest.Docs docs=FileFeaturesTest.provider(service);
        CountDownLatch release=new CountDownLatch(1),started=new CountDownLatch(1);
        java.lang.reflect.Field field=HistoryMirror.class.getDeclaredField("writer");field.setAccessible(true);ExecutorService writer=(ExecutorService)field.get(service.historyMirror);
        try {
            Uri tree=DocumentsContract.buildTreeDocumentUri("feiq.documents","root");service.getSharedPreferences("history_storage",0).edit().putString("tree",tree.toString()).commit();
            writer.execute(()->{started.countDown();try{release.await(10,TimeUnit.SECONDS);}catch(InterruptedException error){Thread.currentThread().interrupt();}});assertTrue(started.await(2,TimeUnit.SECONDS));
            int before=docs.sequence;
            for(int i=0;i<80;i++){service.historyMirror.changed();Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));}
            release.countDown();writer.submit(()->{}).get(10,TimeUnit.SECONDS);assertEquals("慢保存期间重复排队整库导出",before+1,docs.sequence);
            service.historyMirror.close();service.historyMirror.close();service.historyMirror.changed();Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60));
            assertTrue(writer.awaitTermination(5,TimeUnit.SECONDS));assertEquals(before+1,docs.sequence);
        }finally{release.countDown();controller.destroy();}
    }
    @Test public void streamedMirrorRestores105001MessagesAndCoalescesTwentySeconds()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();FileFeaturesTest.Docs docs=FileFeaturesTest.provider(service);
        Uri tree=DocumentsContract.buildTreeDocumentUri("feiq.documents","root");LanNode.Peer peer=peer("first");
        try {
            service.io.submit(()->{
                service.store.peer(peer);android.database.sqlite.SQLiteDatabase db=service.store.getWritableDatabase();db.beginTransaction();
                try(android.database.sqlite.SQLiteStatement insert=db.compileStatement("INSERT INTO messages(peer,packet,outgoing,time,text,state,files,local_files) VALUES(?,?,0,?,'streamed message','已收到','','[]')")) {
                    for(int i=1;i<=105001;i++){insert.bindString(1,peer.id());insert.bindLong(2,i);insert.bindLong(3,i);insert.executeInsert();}db.setTransactionSuccessful();
                }finally{db.endTransaction();}
            }).get(20,TimeUnit.SECONDS);
            List<String> results=new CopyOnWriteArrayList<>();service.historyMirror.migrate(tree,Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION,results::add);waitFor(()->!results.isEmpty());
            String current=service.getSharedPreferences("history_storage",0).getString("current","");assertFalse(results.toString(),current.isEmpty());File backup=docs.files.get(DocumentsContract.getDocumentId(Uri.parse(current)));
            long before=System.nanoTime();
            try(InputStream input=new FileInputStream(backup);HistoryArchive.Backup staged=HistoryArchive.readStream(service,input)) {
                assertEquals(105001,staged.contacts.getJSONObject(0).getLong("messageCount"));
                service.io.submit(()->{
                    service.store.getWritableDatabase().delete("messages",null,null);return HistoryArchive.importSelected(service.store,staged,Collections.singleton(peer.id()));
                }).get(60,TimeUnit.SECONDS);
                assertEquals(105001,service.io.submit(()->android.database.DatabaseUtils.queryNumEntries(service.store.getReadableDatabase(),"messages")).get().longValue());
                assertEquals(0,service.io.submit(()->HistoryArchive.importSelected(service.store,staged,Collections.singleton(peer.id()))).get(60,TimeUnit.SECONDS).intValue());
                service.io.submit(()->service.store.deleteMessages(peer.id(),Collections.singletonList(service.store.findMessage(peer.id(),1,false)))).get();
                assertEquals(0,service.io.submit(()->HistoryArchive.importSelected(service.store,staged,Collections.singleton(peer.id()))).get(60,TimeUnit.SECONDS).intValue());
            }
            System.out.println("METRIC streamed_105001_roundtrip_ms="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-before));
            java.lang.reflect.Field writer=HistoryMirror.class.getDeclaredField("writer");writer.setAccessible(true);ExecutorService background=(ExecutorService)writer.get(service.historyMirror);
            int files=docs.files.size();
            for(int i=0;i<20;i++){service.historyMirror.changed();Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));}
            background.submit(()->{}).get(15,TimeUnit.SECONDS);assertEquals("20秒持续变更被提前整库导出",files,docs.files.size());
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15));background.submit(()->{}).get(20,TimeUnit.SECONDS);assertEquals(files+1,docs.files.size());
            byte[] broken=Files.readAllBytes(backup.toPath());broken[broken.length-1]^=1;
            assertThrows(IOException.class,()->{try(HistoryArchive.Backup ignored=HistoryArchive.readStream(service,new ByteArrayInputStream(broken))) {}});
        }finally{controller.destroy();}
    }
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
    @Test public void firstMigrationSchedulesMessagesWrittenDuringVerification() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        FileFeaturesTest.Docs docs = FileFeaturesTest.provider(service);
        Uri tree = DocumentsContract.buildTreeDocumentUri("feiq.documents", "root");
        SharedPreferences prefs = service.getSharedPreferences("history_storage", 0);
        LanNode.Peer peer = peer("first");
        docs.openedGate = new CountDownLatch(1);
        docs.releaseGate = new CountDownLatch(1);
        try {
            service.io.submit(() -> service.store.message(peer, message(1, "迁移前"), false, true)).get();
            List<String> results = new CopyOnWriteArrayList<>();
            service.historyMirror.migrate(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    results::add);
            assertTrue(docs.openedGate.await(5, TimeUnit.SECONDS));
            service.io.submit(() -> service.store.message(peer, message(2, "校验中到达"), false, true)).get();
            docs.releaseGate.countDown();
            waitFor(() -> !results.isEmpty());
            assertEquals(tree.toString(), service.historyMirror.location());
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16));
            waitFor(() -> !prefs.getBoolean("dirty", true));
            File current = docs.files.get(DocumentsContract.getDocumentId(Uri.parse(prefs.getString("current", ""))));
            try (HistoryArchive.Backup backup = HistoryArchive.readStream(service, new FileInputStream(current))) {
                assertEquals(2, backup.contacts.getJSONObject(0).getLong("messageCount"));
            }
            assertEquals(2, docs.sequence);
        } finally {
            docs.releaseGate.countDown();
            controller.destroy();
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
            docs.corruptRead = false;
            LanNode.Message legacy = message(2, "旧版附件");
            legacy.files.add(new Protocol.Attachment(1, "旧".repeat(88) + ".txt", 64, 1));
            service.io.submit(() -> service.store.message(peer, legacy, false, true)).get();
            service.historyMirror.migrate(tree, flags, results::add);
            waitFor(() -> results.size() == 5);
            assertTrue(results.get(4), results.get(4).contains("附件"));
            assertEquals(current, service.getSharedPreferences("history_storage", 0).getString("current", ""));
            assertArrayEquals(before, Files.readAllBytes(original.toPath()));
            assertEquals(1, docs.files.size());
            service.historyMirror.useInternal(results::add);
            waitFor(() -> results.size() == 6);
            assertTrue(service.historyMirror.location().isEmpty());
            assertTrue(original.isFile());
        }finally{docs.failOpen=false;docs.corruptRead=false;docs.reuse=false;controller.destroy();}
    }
    private static List<View> views(View root){List<View> found=new ArrayList<>();found.add(root);if(root instanceof ViewGroup)for(int i=0;i<((ViewGroup)root).getChildCount();i++)found.addAll(views(((ViewGroup)root).getChildAt(i)));return found;}
    private static Button button(Dialog dialog,String label){return (Button)views(dialog.getWindow().getDecorView()).stream().filter(view->view instanceof Button&&label.contentEquals(((Button)view).getText())).findFirst().orElseThrow();}
    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers="w320dp-h640dp-xhdpi")
    @ConscryptMode(ConscryptMode.Mode.OFF)
    public void associationUsesAvatarRowsAndConfirmsBeforeMergingInBothThemes()throws Exception {
        Context context=RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings",0).edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).commit();
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        LanNode.Listener quiet=new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){}};
        try(LanNode node=new LanNode(TestPorts.chat(),true,"associate-ui","host","本机","",quiet)) {
            TlsFilePeer.enable(node);service.node=node;
            LanNode.Peer old=peer("first"),current=peer("second");old.name="旧电脑 中文 English 很长的联系人名称";current.fingerprint="a".repeat(64);
            assertTrue(node.security().ensureTrusted(current.deviceId,current.fingerprint,current.name));
            service.queue(()->{service.store.message(old,message(1,"旧会话消息"),false,true);service.store.message(current,message(2,"当前消息"),false,true);service.publish();});
            waitFor(()->service.conversations().size()==2);
            for(boolean dark:new boolean[]{false,true}) {
                context.getSharedPreferences("settings",0).edit().putBoolean("dark_mode",dark).putBoolean("follow_system_theme",false).commit();
                try(ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup()) {
                    MainActivity activity=ac.get();waitFor(()->activity.service==service);
                    ChatStore.Conversation target=service.conversations().stream().filter(c->c.peer.id().equals(current.id())).findFirst().orElseThrow();
                    HistoryStorageUi ui=new HistoryStorageUi(activity);ui.associate(target);
                    waitFor(()->{Dialog dialog=org.robolectric.shadows.ShadowDialog.getLatestDialog();return dialog!=null&&dialog.isShowing()&&views(dialog.getWindow().getDecorView()).stream().anyMatch(v->v.getContentDescription()!=null&&v.getContentDescription().toString().startsWith("关联旧会话："));});
                    Dialog picker=org.robolectric.shadows.ShadowDialog.getLatestDialog();View decor=picker.getWindow().getDecorView();
                    List<View> rows=new ArrayList<>();for(View view:views(decor))if(view.getContentDescription()!=null&&view.getContentDescription().toString().startsWith("关联旧会话："))rows.add(view);
                    assertEquals(1,rows.size());assertTrue(views(rows.get(0)).stream().anyMatch(v->v.getBackground() instanceof AvatarDrawable&&"builtin:5".equals(((AvatarDrawable)v.getBackground()).avatarValue())));
                    decor.measure(View.MeasureSpec.makeMeasureSpec(640,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(1280,View.MeasureSpec.EXACTLY));decor.layout(0,0,640,1280);
                    for(View view:views(rows.get(0)))if(view.getParent() instanceof ViewGroup)assertTrue(view.getRight()<=((ViewGroup)view.getParent()).getWidth());
                    android.graphics.Bitmap bitmap=android.graphics.Bitmap.createBitmap(640,1280,android.graphics.Bitmap.Config.ARGB_8888);decor.draw(new android.graphics.Canvas(bitmap));
                    File folder=new File(System.getProperty("feiq.previewDir"));assertTrue(folder.isDirectory()||folder.mkdirs());try(OutputStream output=new FileOutputStream(new File(folder,"associate-"+dark+".png"))){bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,output);}bitmap.recycle();
                    rows.get(0).performClick();assertFalse(picker.isShowing());Dialog confirm=org.robolectric.shadows.ShadowDialog.getLatestDialog();assertNotSame(picker,confirm);
                    button(confirm,"关联并合并").performClick();waitFor(()->{try(ChatStore store=new ChatStore(context)){return store.history(current.id()).size()==2;}});
                    try(ChatStore store=new ChatStore(context)){assertEquals(1,store.history(old.id()).size());assertEquals("已导入记录",store.history(current.id()).stream().filter(m->m.text.equals("旧会话消息")).findFirst().orElseThrow().state);}
                }
            }
        }finally{service.node=null;sc.destroy();}
    }
    @Test @ConscryptMode(ConscryptMode.Mode.OFF)
    public void associationRejectedAfterServiceStopResetsBusyAndCanRetry() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", 0).edit()
                .putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(service, ChatService.class), service.onBind(new Intent()));
        LanNode.Listener quiet = new LanNode.Listener() {
            public void peersChanged() { }
            public void error(String value) { }
            public void message(LanNode.Peer peer, LanNode.Message message, boolean update) { }
        };
        try (LanNode node = new LanNode(TestPorts.chat(), true, "associate-stop", "host", "本机", "", quiet)) {
            TlsFilePeer.enable(node);
            service.node = node;
            LanNode.Peer old = peer("first"), current = peer("second");
            current.fingerprint = "a".repeat(64);
            node.security().ensureTrusted(current.deviceId, current.fingerprint, current.name);
            service.queue(() -> {
                service.store.message(old, message(1, "旧会话消息"), false, true);
                service.store.message(current, message(2, "当前消息"), false, true);
                service.publish();
            });
            waitFor(() -> service.conversations().size() == 2);
            try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity = ac.get();
                waitFor(() -> activity.service == service);
                ChatStore.Conversation target = service.conversations().stream()
                        .filter(c -> c.peer.id().equals(current.id())).findFirst().orElseThrow();
                HistoryStorageUi ui = new HistoryStorageUi(activity);
                ui.associate(target);
                waitFor(() -> {
                    Dialog dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog();
                    return dialog != null && dialog.isShowing() && views(dialog.getWindow().getDecorView()).stream()
                            .anyMatch(v -> v.getContentDescription() != null
                                && v.getContentDescription().toString().startsWith("关联旧会话："));
                });
                Dialog picker = org.robolectric.shadows.ShadowDialog.getLatestDialog();
                views(picker.getWindow().getDecorView()).stream()
                        .filter(v -> v.getContentDescription() != null
                            && v.getContentDescription().toString().startsWith("关联旧会话："))
                        .findFirst().orElseThrow().performClick();
                service.stopped = true;
                button(org.robolectric.shadows.ShadowDialog.getLatestDialog(), "关联并合并").performClick();
                java.lang.reflect.Field busy = HistoryStorageUi.class.getDeclaredField("busy");
                busy.setAccessible(true);
                assertFalse("队列拒绝后仍锁住全部历史操作", busy.getBoolean(ui));
                assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("服务已停止"));
                service.stopped = false;
                ui.associate(target);
                waitFor(() -> org.robolectric.shadows.ShadowDialog.getLatestDialog().isShowing());
                assertTrue(org.robolectric.shadows.ShadowDialog.getLatestDialog().isShowing());
            }
        } finally {
            service.stopped = false;
            service.node = null;
            sc.destroy();
        }
    }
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
