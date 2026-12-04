package org.feiqlight.android;

import android.content.*;
import android.os.Looper;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.*;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
@ConscryptMode(ConscryptMode.Mode.OFF)
public final class ServiceSchedulingTest {
    private static final LanNode.Listener QUIET=new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){}};
    @Test public void blockedPairingAndSearchLeaveMessageQueueResponsive()throws Exception {
        Context context=RuntimeEnvironment.getApplication();context.getSharedPreferences("settings",0).edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).commit();
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        ExecutorService accept=Executors.newSingleThreadExecutor();CountDownLatch releaseSearch=new CountDownLatch(1);
        try(ServerSocket stalled=new ServerSocket(0,2,InetAddress.getLoopbackAddress());LanNode node=new LanNode(TestPorts.chat(),true,"schedule-test","host","本机","",QUIET)) {
            TlsFilePeer.enable(node);node.start();service.node=node;service.io.submit(()->{}).get(3,TimeUnit.SECONDS);
            LanNode.Peer peer=new LanNode.Peer(new InetSocketAddress(InetAddress.getLoopbackAddress(),stalled.getLocalPort()),"stall","host","等待配对","");peer.deviceId="a".repeat(32);peer.fingerprint="b".repeat(64);
            Future<Socket> connecting=accept.submit(stalled::accept);service.enableClipboardSync(peer,()->{},error->{});
            try(Socket socket=connecting.get(3,TimeUnit.SECONDS)) {
                assertEquals('F',socket.getInputStream().read());
                CountDownLatch searched=new CountDownLatch(1);
                service.searchGlobal("测试",()->{searched.countDown();try{return releaseSearch.await(5,TimeUnit.SECONDS);}catch(InterruptedException stopped){Thread.currentThread().interrupt();return false;}},rows->{},error->{});
                assertTrue(searched.await(3,TimeUnit.SECONDS));
                LanNode.Message message=new LanNode.Message();message.number=17;message.time=17;message.text="配对等待时收到的消息";message.state="已收到";
                service.incoming(peer,message,false);
                long begin=System.nanoTime();service.io.submit(()->{}).get(300,TimeUnit.MILLISECONDS);
                assertEquals(message.text,service.io.submit(()->service.store.findMessage(peer.id(),17,false).text).get(300,TimeUnit.MILLISECONDS));
                AtomicBoolean loaded=new AtomicBoolean();service.chatPage(peer.id(),null,()->true,page->loaded.set(!page.rows.isEmpty()),error->fail(error));
                service.io.submit(()->{}).get(300,TimeUnit.MILLISECONDS);Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20));assertTrue(loaded.get());
                System.out.println("METRIC blocked_pairing_message_queue_ms="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-begin));
            }
        }finally{releaseSearch.countDown();service.node=null;controller.destroy();accept.shutdownNow();}
    }
    @Test public void retrySkipsProviderQueriesForTwoThousandSavedFiles()throws Exception {
        Context context=RuntimeEnvironment.getApplication();context.getSharedPreferences("settings",0).edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).putBoolean(ReceivedStorage.AUTO_RETRY,true).commit();
        AtomicInteger queries=new AtomicInteger();
        ContentProvider provider=new ContentProvider(){
            public boolean onCreate(){return true;}
            public android.database.Cursor query(android.net.Uri uri,String[] projection,String selection,String[] args,String order){queries.incrementAndGet();return new android.database.MatrixCursor(projection);}
            public String getType(android.net.Uri uri){return "text/plain";}
            public android.net.Uri insert(android.net.Uri uri,ContentValues values){throw new UnsupportedOperationException();}
            public int update(android.net.Uri uri,ContentValues values,String where,String[] args){throw new UnsupportedOperationException();}
            public int delete(android.net.Uri uri,String where,String[] args){throw new UnsupportedOperationException();}
        };
        android.content.pm.ProviderInfo info=new android.content.pm.ProviderInfo();info.authority="feiq.saved.scheduling";provider.attachInfo(context,info);org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(info.authority,provider);
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        try(LanNode node=new LanNode(TestPorts.chat(),true,"saved-test","host","本机","",QUIET)) {
            TlsFilePeer.enable(node);node.start();service.node=node;
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:31425"),"saved","host","已保存","");peer.deviceId="c".repeat(32);peer.fingerprint="d".repeat(64);node.security().ensureTrusted(peer.deviceId,peer.fingerprint,peer.name);node.rememberPeers(Collections.singletonList(peer));peer.online=true;
            service.io.submit(()->{
                android.database.sqlite.SQLiteDatabase db=service.store.getWritableDatabase();db.beginTransaction();
                SharedPreferences.Editor locations=context.getSharedPreferences("received_locations",0).edit();
                try{for(int i=0;i<2000;i++) {
                    LanNode.Message message=new LanNode.Message();message.number=i+1;message.time=i+1;message.text="已保存";message.state="已保存";
                    Protocol.Attachment file=new Protocol.Attachment(0,"saved.txt",1,0);file.sha256="e".repeat(64);message.files.add(file);service.store.message(peer,message,false,false);
                    service.store.transfer(ChatService.fileKey(peer.id(),message.number,0,false),peer.id(),message.number,100,"已保存");
                    String name=service.receivedFile(peer,message.number,file).getName();locations.putString(name,"content://feiq.saved.scheduling/tree/root/document/file").putString(name+".tree","content://feiq.saved.scheduling/tree/root");
                }db.setTransactionSuccessful();locations.commit();}finally{db.endTransaction();}
            }).get(15,TimeUnit.SECONDS);
            queries.set(0);long begin=System.nanoTime();service.scheduleAutoRetry();service.io.submit(()->{}).get(3,TimeUnit.SECONDS);
            long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-begin);assertTrue("历史扫描占用消息队列："+elapsed,elapsed<50);
            service.archive.submit(()->{}).get(10,TimeUnit.SECONDS);assertEquals(0,queries.get());System.out.println("METRIC saved_2000_retry_io_queue_ms="+elapsed);
        }finally{service.node=null;controller.destroy();}
    }
}
