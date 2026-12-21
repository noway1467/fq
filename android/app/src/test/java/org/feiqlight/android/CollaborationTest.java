package org.feiqlight.android;

import android.app.*;
import android.content.*;
import android.database.sqlite.SQLiteDatabase;
import android.os.Looper;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.ServiceController;
import java.io.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
public class CollaborationTest {
    @org.robolectric.annotation.Implements(className="android.app.SharedPreferencesImpl$EditorImpl",isInAndroidSdk=false)
    public static class FailingCommitEditor extends org.robolectric.shadows.ShadowSharedPreferences.ShadowSharedPreferencesEditorImpl {
        static int failures;
        @Override @org.robolectric.annotation.Implementation protected boolean commit(){
            boolean committed=super.commit();
            if(failures>0){failures--;return false;}
            return committed;
        }
    }
    private static LanNode.Listener listener(List<LanNode.Message> inbox){return new LanNode.Listener(){
        public void peersChanged(){}public void error(String text){}
        public void message(LanNode.Peer peer,LanNode.Message message,boolean update){if(!update)inbox.add(message);}
    };}
    private static void waitFor(BooleanSupplier condition)throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while(!condition.getAsBoolean()&&System.nanoTime()<until){Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30));Thread.sleep(10);}
        assertTrue("等待目标状态超时",condition.getAsBoolean());
    }
    @Test public void incomingAckWaitsForSqliteAndOriginalPacketSurvivesRetry() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        CountDownLatch rejected = new CountDownLatch(1);
        BlockingQueue<LanNode.Message> outcomes = new LinkedBlockingQueue<>();
        LanNode.Listener send = new LanNode.Listener() {
            public void peersChanged() { }
            public void error(String text) { }
            public void message(LanNode.Peer peer, LanNode.Message message, boolean update) {
                if (update && (message.canRetry() || "已送达".equals(message.state))) outcomes.add(message);
            }
        };
        LanNode.Listener receive = new LanNode.Listener() {
            public void peersChanged() { }
            public void error(String text) { }
            public void message(LanNode.Peer peer, LanNode.Message message, boolean update) {
                try { service.incoming(peer, message, update); }
                catch (IllegalStateException failure) {
                    rejected.countDown();
                    throw failure;
                }
            }
        };
        try (LanNode a = new LanNode(TestPorts.chat(), true, "sender", "test", "甲", "", send);
             LanNode b = new LanNode(TestPorts.chat(), true, "receiver", "test", "乙", "", receive)) {
            TlsFilePeer.enable(a);
            TlsFilePeer.enable(b);
            a.start();
            b.start();
            a.probe(LanNode.endpoint("127.0.0.1:" + b.port()));
            waitFor(() -> a.peers().size() == 1 && b.peers().size() == 1);
            LanNode.Peer target = a.peers().get(0);
            a.verifyPeer(target);
            String source = b.peers().get(0).id();
            service.io.submit(() -> service.store.getWritableDatabase().execSQL("CREATE TRIGGER fail_insert " +
                    "BEFORE INSERT ON messages BEGIN SELECT RAISE(ABORT,'测试写入失败'); END")).get(5, TimeUnit.SECONDS);
            LanNode.Message sent = a.sendMessage(target, "保存后才确认", Collections.emptyList());
            assertTrue("接收线程没有得知写入失败", rejected.await(5, TimeUnit.SECONDS));
            LanNode.Message failed = outcomes.poll(40, TimeUnit.SECONDS);
            assertNotNull("发送方没有收到失败状态", failed);
            assertTrue(failed.state, failed.canRetry());
            assertTrue(service.io.submit(() -> service.store.history(source).isEmpty()).get(5, TimeUnit.SECONDS));
            service.io.submit(() -> service.store.getWritableDatabase().execSQL("DROP TRIGGER fail_insert")).get(5, TimeUnit.SECONDS);
            a.retryMessage(target, failed);
            LanNode.Message delivered = outcomes.poll(15, TimeUnit.SECONDS);
            assertNotNull("原号重试没有结果", delivered);
            assertEquals("已送达", delivered.state);
            assertEquals(sent.number, delivered.number);
            try (ChatStore reader = new ChatStore(service)) {
                List<LanNode.Message> history = reader.history(source);
                assertEquals(1, history.size());
                assertEquals(sent.number, history.get(0).number);
                assertEquals(sent.text, history.get(0).text);
                assertEquals(1, reader.conversations().get(0).unread);
            }
        } finally {
            controller.destroy();
        }
    }

    @Test public void tlsRepliesKeepDirectionAndClipboardNeverEntersHistory()throws Exception {
        List<LanNode.Message> inbox=new CopyOnWriteArrayList<>();
        try(LanNode a=new LanNode(TestPorts.chat(),true,"a","test","甲","",listener(new CopyOnWriteArrayList<>()));
            LanNode b=new LanNode(TestPorts.chat(),true,"b","test","乙","",listener(inbox))){
            TlsFilePeer.enable(a);TlsFilePeer.enable(b);a.start();b.start();a.probe(LanNode.endpoint("127.0.0.1:"+b.port()));
            waitFor(()->a.peers().size()==1&&b.peers().size()==1);LanNode.Peer peer=a.peers().get(0);a.verifyPeer(peer);
            LanNode.Message reference=new LanNode.Message();reference.number=73;reference.outgoing=true;reference.text="原消息";
            a.sendReply(peer,"引用自己",Collections.emptyList(),reference,null);waitFor(()->inbox.size()==1);
            assertEquals(73,inbox.get(0).replyPacket);assertFalse(inbox.get(0).replyOutgoing);
            reference.outgoing=false;a.sendReply(peer,"引用对方",Collections.emptyList(),reference,null);waitFor(()->inbox.size()==2);
            assertEquals(73,inbox.get(1).replyPacket);assertTrue(inbox.get(1).replyOutgoing);
            List<String> clipboard=new ArrayList<>();b.clipboardReceiver=(sender,text,authorized)->{if(!authorized.getAsBoolean())return "REJECTED";clipboard.add(text);return "OK";};
            assertEquals("DISABLED",LanClipboard.push(a,peer,"中文😀\n多行"));assertTrue(clipboard.isEmpty());
            b.allowClipboardPush=true;assertEquals("OK",LanClipboard.push(a,peer,"中文😀\n多行"));assertEquals(List.of("中文😀\n多行"),clipboard);
            assertEquals(2,inbox.size());
            for(String invalid:new String[]{"","a".repeat(4001),"nul\0","\ud800"}){
                try{LanClipboard.push(a,peer,invalid);fail("非法文本未拒绝");}catch(IOException expected){}
            }
            assertEquals(1,clipboard.size());a.security().forget(peer.deviceId);
            try{LanClipboard.push(a,peer,"撤信后");fail("未信任设备仍可推送");}catch(IOException expected){}
        }
    }
    @Test public void versionNineMigrationPreservesMessagesAndReplyFields()throws Exception {
        Context context=RuntimeEnvironment.getApplication();File path=context.getDatabasePath("chat.db");path.getParentFile().mkdirs();
        try(SQLiteDatabase old=SQLiteDatabase.openOrCreateDatabase(path,null)) {
            // 第 9 版已有逐附件状态表，第 13 版升级需从它回填重试策略。
            old.execSQL("CREATE TABLE transfer_states(task TEXT PRIMARY KEY, peer TEXT NOT NULL, packet INTEGER NOT NULL, "
                    + "percent INTEGER NOT NULL, state TEXT NOT NULL, time INTEGER NOT NULL)");
            old.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY,peer TEXT,packet INTEGER,outgoing INTEGER,time INTEGER,text TEXT,state TEXT,files TEXT,local_files TEXT DEFAULT '[]')");
            old.execSQL("INSERT INTO messages(peer,packet,outgoing,time,text,state,files) VALUES('peer',7,0,1,'旧消息','已收到','')");old.setVersion(9);
        }
        try(ChatStore store=new ChatStore(context)){
            LanNode.Message original=store.findMessage("peer",7,false);assertEquals("旧消息",original.text);assertEquals(0,original.replyPacket);
            assertEquals(16, store.getReadableDatabase().getVersion());
            assertTrue(store.taskIndex.page(null, null, 50).isEmpty());
            assertNull(original.textRecipient);
            store.getWritableDatabase().execSQL("UPDATE messages SET reply_packet=7,reply_outgoing=1,reply_sender='我',reply_preview='原摘要' WHERE packet=7");
            store.incomingCancellation("peer:8:0");
        }
        try(ChatStore reopened=new ChatStore(context)){
            LanNode.Message result=reopened.findMessage("peer",7,false);assertEquals(7,result.replyPacket);assertTrue(result.replyOutgoing);assertEquals("原摘要",result.replyPreview);
            assertEquals(List.of("peer:8:0"),reopened.incomingCancellations());
        }
    }
    @Test public void earlyCancellationSurvivesServiceRestart()throws Exception {
        ServiceController<ChatService> first=Robolectric.buildService(ChatService.class).create();ChatService service=first.get();
        service.io.submit(()->service.store.incomingCancellation("device:"+"a".repeat(32)+":900:0")).get();first.destroy();
        ServiceController<ChatService> next=Robolectric.buildService(ChatService.class).create();
        try{next.get().io.submit(()->{}).get();assertTrue(next.get().incomingOfferCanceled("device:"+"a".repeat(32),900,0));assertFalse(next.get().incomingOfferCanceled("device:"+"a".repeat(32),900,1));}
        finally{next.destroy();}
    }
    @Test public void clipboardInboxUsesForegroundAndExpiredCallbackCannotWrite()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        try {
            service.getSharedPreferences("settings",0).edit().putBoolean("allow_lan_clipboard_push",true).commit();
            service.observe(new ChatService.Observer(){public void changed(){}public void error(String text){}public boolean foreground(){return true;}});
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:31000"),"peer","host","发送方","");
            ClipboardManager clipboard=service.getSystemService(ClipboardManager.class);clipboard.setPrimaryClip(ClipData.newPlainText("baseline","原内容"));
            org.robolectric.shadows.ShadowToast.reset();
            CompletableFuture<String> allowed=CompletableFuture.supplyAsync(()->service.clipboardInbox.receive(peer,"新文本😀",()->true));
            waitFor(allowed::isDone);assertEquals("OK",allowed.get());assertEquals("新文本😀",clipboard.getPrimaryClip().getItemAt(0).getText().toString());
            assertEquals("接收成功不应弹飞Q提示",0,org.robolectric.shadows.ShadowToast.shownToastCount());
            CompletableFuture<String> delayed=CompletableFuture.supplyAsync(()->service.clipboardInbox.receive(peer,"超时文本",()->true));
            assertEquals("UNAVAILABLE", delayed.get(6, TimeUnit.SECONDS));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("新文本😀",clipboard.getPrimaryClip().getItemAt(0).getText().toString());
            CompletableFuture<String> revoked=CompletableFuture.supplyAsync(()->service.clipboardInbox.receive(peer,"撤权文本",()->false));waitFor(revoked::isDone);
            assertEquals("REJECTED",revoked.get());assertEquals("新文本😀",clipboard.getPrimaryClip().getItemAt(0).getText().toString());
        }finally{controller.destroy();}
    }
    @Test public void clipboardSyncPersistsSuppressesEchoAndReceivesInBackground()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        List<String> delivered=new CopyOnWriteArrayList<>();
        try(LanNode a=new LanNode(TestPorts.chat(),true,"sync-a","test","甲","",listener(new CopyOnWriteArrayList<>()));
            LanNode b=new LanNode(TestPorts.chat(),true,"sync-b","test","乙","",listener(new CopyOnWriteArrayList<>()))){
            TlsFilePeer.enable(a);TlsFilePeer.enable(b);a.start();b.start();a.probe(LanNode.endpoint("127.0.0.1:"+b.port()));waitFor(()->a.peers().size()==1&&b.peers().size()==1);
            LanNode.Peer peer=a.peers().get(0);a.verifyPeer(peer);LanNode.Peer reverse=b.peers().get(0);b.verifyPeer(reverse);
            service.node=a;a.clipboardSyncAllowed=service.clipboardSync::enabled;a.clipboardReceiver=service.clipboardInbox;
            b.allowClipboardPush=true;b.clipboardReceiver=(sender,text,authorized)->{if(!authorized.getAsBoolean())return "REJECTED";delivered.add(text);return "OK";};
            ChatService.Observer observer=new ChatService.Observer(){public void changed(){}public void error(String text){}public boolean foreground(){return true;}};
            service.observe(observer);
            ClipboardManager clipboard=service.getSystemService(ClipboardManager.class);clipboard.setPrimaryClip(ClipData.newPlainText("test","初始 中文😀"));
            service.clipboardSync.setEnabled(peer,true);waitFor(()->delivered.size()==1);
            waitFor(()->{try{java.lang.reflect.Field busy=ClipboardSync.class.getDeclaredField("busy");busy.setAccessible(true);return !busy.getBoolean(service.clipboardSync);}catch(ReflectiveOperationException error){throw new AssertionError(error);}});
            java.lang.reflect.Method poll=ClipboardSync.class.getDeclaredMethod("sendPending");poll.setAccessible(true);
            peer.online=false;poll.invoke(service.clipboardSync);peer.online=true;poll.invoke(service.clipboardSync);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));Thread.sleep(150);assertEquals("重连重复发送了已确认内容",1,delivered.size());
            assertTrue(new ClipboardSync(service).enabled(peer));
            clipboard.clearPrimaryClip();service.clipboardSync.readCurrent();
            clipboard.setPrimaryClip(ClipData.newPlainText("test","初始 中文😀"));
            poll.invoke(service.clipboardSync);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
            assertEquals("空快照后的同文复制不能重投已确认端",1,delivered.size());
            clipboard.setPrimaryClip(ClipData.newPlainText("test","本机新文本"));
            waitFor(()->delivered.size()==2);
            service.remove(observer);
            org.robolectric.shadows.ShadowToast.reset();
            CompletableFuture<String> incoming=CompletableFuture.supplyAsync(()->{try{return LanClipboard.push(b,reverse,"后台接收 English");}catch(IOException error){throw new CompletionException(error);}});
            waitFor(incoming::isDone);assertEquals("OK",incoming.get());assertEquals("后台接收 English",clipboard.getPrimaryClip().getItemAt(0).getText().toString());
            assertEquals("后台同步成功不应弹飞Q提示",0,org.robolectric.shadows.ShadowToast.shownToastCount());
            service.observe(observer);
            service.clipboardSync.readCurrent();
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
            assertEquals(2,delivered.size());
            service.clipboardSync.setEnabled(peer,false);clipboard.setPrimaryClip(ClipData.newPlainText("test","关闭后内容"));
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
            assertEquals(2,delivered.size());
            assertEquals("DISABLED",LanClipboard.push(b,reverse,"关闭后接收"));assertFalse(new ClipboardSync(service).enabled(peer));
            a.security().forget(peer.deviceId);try{service.clipboardSync.setEnabled(peer,true);fail("撤信后仍开启同步");}catch(IOException expected){}
        }finally{service.node=null;controller.destroy();}
    }
    @Test @Config(shadows=FailingCommitEditor.class)
    public void clipboardSyncFailedCommitRestoresAuthorization()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        try {
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:31000"),"peer","host","接收方","");peer.deviceId="a".repeat(32);peer.fingerprint="b".repeat(64);
            SharedPreferences prefs=service.getSharedPreferences("settings",0);
            Set<String> original=Collections.singleton(peer.deviceId+"|"+peer.fingerprint);assertTrue(prefs.edit().putStringSet("clipboard_sync_peers",original).commit());
            for(int failures:new int[]{1,2}) {
                FailingCommitEditor.failures=failures;
                IOException error=assertThrows(IOException.class,()->service.clipboardSync.setEnabled(peer,false));
                assertTrue(error.getMessage().contains("恢复"));assertEquals(original,prefs.getStringSet("clipboard_sync_peers",Collections.emptySet()));assertTrue(service.clipboardSync.enabled(peer));
            }
            FailingCommitEditor.failures=0;service.clipboardSync.setEnabled(peer,false);assertFalse(service.clipboardSync.enabled(peer));
        }finally{FailingCommitEditor.failures=0;controller.destroy();}
    }
    @Test public void shizukuDefaultsAndMissingAuthorizationNeverStartReading()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        try {
            assertFalse(service.shizukuClipboard.enabled());assertFalse(service.shizukuClipboard.authorized());
            assertTrue(service.shizukuClipboard.status().startsWith("已关闭"));
            service.shizukuClipboard.setEnabled(true);assertTrue(service.shizukuClipboard.enabled());
            assertTrue(service.shizukuClipboard.status().contains("等待 Shizuku"));
            service.getSharedPreferences("settings",0).edit().putBoolean("auto_receive",false).commit();assertTrue(service.shizukuClipboard.enabled());
            assertThrows(IllegalStateException.class,()->service.shizukuClipboard.requestPermission());
            service.shizukuClipboard.setEnabled(false);assertFalse(service.shizukuClipboard.enabled());
        }finally{controller.destroy();}
    }
    @Test @Config(shadows=FailingCommitEditor.class)
    public void shizukuFailedSaveAndLateReadCannotReenableSync()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        try {
            FailingCommitEditor.failures=1;assertThrows(IOException.class,()->service.shizukuClipboard.setEnabled(true));assertFalse(service.shizukuClipboard.enabled());
            int before=service.clipboardSync.revision();service.clipboardSync.cancelPending();assertTrue(service.clipboardSync.revision()>before);
            before=service.clipboardSync.revision();service.clipboardSync.acceptText("授权失效后的旧结果");assertEquals(before,service.clipboardSync.revision());
        }finally{FailingCommitEditor.failures=0;controller.destroy();}
    }
}
