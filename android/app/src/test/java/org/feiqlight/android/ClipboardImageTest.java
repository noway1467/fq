package org.feiqlight.android;

import android.content.*;
import android.database.DatabaseUtils;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Looper;
import java.io.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class ClipboardImageTest {
    private Context context;
    private ClipboardImageProvider provider;
    private static final LanNode.Listener QUIET=new LanNode.Listener(){
        public void peersChanged(){}public void error(String text){}
        public void message(LanNode.Peer peer,LanNode.Message message,boolean update){}
    };
    @Before public void setup() {
        context=RuntimeEnvironment.getApplication();
        provider=Robolectric.buildContentProvider(ClipboardImageProvider.class).create().get();
        ShadowContentResolver.registerProviderInternal(context.getPackageName()+".clipboard",provider);
    }
    static byte[] png(int color)throws IOException {
        Bitmap bitmap=Bitmap.createBitmap(64,48,Bitmap.Config.ARGB_8888);bitmap.eraseColor(color);bitmap.setPixel(3,4,0x80336699);
        try(ByteArrayOutputStream encoded=new ByteArrayOutputStream()) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,encoded));return encoded.toByteArray();
        } finally {bitmap.recycle();}
    }
    private static void waitFor(BooleanSupplier condition)throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while(!condition.getAsBoolean()&&System.nanoTime()<until){Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(30));Thread.sleep(10);}
        assertTrue("等待图片同步状态超时",condition.getAsBoolean());
    }
    private File folder(){return new File(context.getCacheDir(),"clipboard-sync");}
    private byte[] read(Uri uri)throws IOException {try(InputStream input=context.getContentResolver().openInputStream(uri)){assertNotNull(input);return input.readAllBytes();}}

    @Test public void imageUriSupportsRealReadOnlyPasteAndBoundedExpiry()throws Exception {
        byte[] image=png(0xffdd8844);Uri uri=ClipboardImageProvider.store(context,image);
        assertEquals("image/png",context.getContentResolver().getType(uri));assertArrayEquals(image,read(uri));
        assertThrows(FileNotFoundException.class,()->provider.openFile(uri,"w"));
        assertThrows(FileNotFoundException.class,()->provider.openFile(Uri.parse("content://"+context.getPackageName()+".clipboard/../outside.png"),"r"));
        assertThrows(UnsupportedOperationException.class,()->provider.delete(uri,null,null));
        for(int i=0;i<6;i++)ClipboardImageProvider.store(context,image);
        assertEquals(4,Objects.requireNonNull(folder().listFiles()).length);
        Uri latest=ClipboardImageProvider.store(context,image);File file=new File(folder(),latest.getLastPathSegment());
        assertTrue(file.setLastModified(System.currentTimeMillis()-ClipboardImageProvider.LIFETIME-10000));
        assertThrows(FileNotFoundException.class,()->provider.openFile(latest,"r"));
        ClipboardImageProvider.store(context,image);assertFalse(file.exists());
    }
    @Test public void pngValidationRejectsBadDimensionsOversizeAndBrokenImage()throws Exception {
        byte[] image=png(0xff112233);assertArrayEquals(image,LanClipboard.image(image));assertArrayEquals(image,ClipboardImage.normalize(image));
        byte[] huge=image.clone();huge[16]=0;huge[17]=0;huge[18]=0x40;huge[19]=0;
        assertThrows(IOException.class,()->LanClipboard.image(huge));
        assertThrows(IOException.class,()->LanClipboard.image(new byte[LanClipboard.MAX_IMAGE_BYTES+1]));
        assertThrows(IOException.class,()->ClipboardImage.normalize(Arrays.copyOf(image,45)));
    }
    @Test public void jpegClipboardConversionPreservesCameraOrientation()throws Exception {
        File file=new File(context.getCacheDir(),"rotated-clipboard.jpg");Bitmap source=Bitmap.createBitmap(64,48,Bitmap.Config.ARGB_8888);source.eraseColor(0xffbb7733);
        try(FileOutputStream output=new FileOutputStream(file)){assertTrue(source.compress(Bitmap.CompressFormat.JPEG,100,output));}finally{source.recycle();}
        android.media.ExifInterface exif=new android.media.ExifInterface(file);exif.setAttribute(android.media.ExifInterface.TAG_ORIENTATION,"6");exif.saveAttributes();
        byte[] png=ClipboardImage.normalize(java.nio.file.Files.readAllBytes(file.toPath()));Bitmap pasted=android.graphics.BitmapFactory.decodeByteArray(png,0,png.length);
        try{assertNotNull(pasted);assertEquals(48,pasted.getWidth());assertEquals(64,pasted.getHeight());}finally{if(pasted!=null)pasted.recycle();}
    }
    @Test public void clipboardSyncReadsImageAndBackgroundReceiptDoesNotEchoOrEnterHistory()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        List<byte[]> delivered=new CopyOnWriteArrayList<>();
        try(LanNode a=new LanNode(TestPorts.chat(),true,"image-a","test","甲","",QUIET);
            LanNode b=new LanNode(TestPorts.chat(),true,"image-b","test","乙","",QUIET)) {
            service.io.submit(()->{}).get();TlsFilePeer.enable(a);TlsFilePeer.enable(b);a.start();b.start();a.probe(LanNode.endpoint("127.0.0.1:"+b.port()));
            waitFor(()->a.peers().size()==1&&b.peers().size()==1);LanNode.Peer peer=a.peers().get(0);a.verifyPeer(peer);LanNode.Peer reverse=b.peers().get(0);b.verifyPeer(reverse);
            service.node=a;a.clipboardSyncAllowed=service.clipboardSync::enabled;a.clipboardReceiver=service.clipboardInbox;
            b.allowClipboardPush=true;b.clipboardReceiver=new LanClipboard.Receiver(){
                public String receive(LanNode.Peer sender,String text,BooleanSupplier authorized){return "OK";}
                public String receiveImage(LanNode.Peer sender,byte[] png,BooleanSupplier authorized){if(!authorized.getAsBoolean())return "REJECTED";delivered.add(png);return "OK";}
            };
            ChatService.Observer foreground=new ChatService.Observer(){public void changed(){}public void error(String text){}public boolean foreground(){return true;}};
            service.observe(foreground);ClipboardManager clipboard=service.getSystemService(ClipboardManager.class);clipboard.clearPrimaryClip();service.clipboardSync.setEnabled(peer,true);
            byte[] copied=png(0xffbb6633);Uri local=ClipboardImageProvider.store(context,copied);
            clipboard.setPrimaryClip(ClipData.newUri(context.getContentResolver(),"合成截图",local));service.clipboardSync.readCurrent();
            waitFor(()->delivered.size()==1);assertArrayEquals(copied,delivered.get(0));
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));Thread.sleep(100);
            java.lang.reflect.Method poll=ClipboardSync.class.getDeclaredMethod("sendPending");poll.setAccessible(true);
            peer.online=false;poll.invoke(service.clipboardSync);peer.online=true;poll.invoke(service.clipboardSync);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));Thread.sleep(100);assertEquals(1,delivered.size());
            service.remove(foreground);byte[] incoming=png(0xff4466bb);
            CompletableFuture<String> received=CompletableFuture.supplyAsync(()->{try{return LanClipboard.pushImage(b,reverse,incoming,()->true);}catch(IOException error){throw new CompletionException(error);}});
            waitFor(received::isDone);assertEquals("OK",received.get());Uri receivedUri=clipboard.getPrimaryClip().getItemAt(0).getUri();
            assertNotNull(receivedUri);assertTrue(clipboard.getPrimaryClip().getDescription().hasMimeType("image/png"));assertArrayEquals(incoming,read(receivedUri));
            service.observe(foreground);service.clipboardSync.readCurrent();Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));Thread.sleep(100);assertEquals("远端图片被回传",1,delivered.size());
            assertEquals(0,DatabaseUtils.longForQuery(service.store.getReadableDatabase(),"SELECT count(*) FROM messages",null));
            service.clipboardSync.setEnabled(peer,false);assertEquals("DISABLED",LanClipboard.pushImage(b,reverse,incoming,()->true));
            a.security().forget(peer.deviceId);assertThrows(IOException.class,()->LanClipboard.pushImage(a,peer,copied,()->true));
        } finally {service.node=null;controller.destroy();}
    }
    @Test public void expiredImageCallbackCannotOverwriteClipboardAndCleansTemporaryCopy()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        try {
            service.getSharedPreferences("settings",0).edit().putBoolean("allow_lan_clipboard_push",true).commit();
            service.observe(new ChatService.Observer(){public void changed(){}public void error(String text){}public boolean foreground(){return true;}});
            ClipboardManager clipboard=service.getSystemService(ClipboardManager.class);clipboard.setPrimaryClip(ClipData.newPlainText("baseline","保留原剪贴板"));
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:31000"),"peer","host","发送方","");byte[] image=png(0xffaa5533);
            CompletableFuture<String> delayed=CompletableFuture.supplyAsync(()->service.clipboardInbox.receiveImage(peer,image,()->true));
            assertEquals("UNAVAILABLE", delayed.get(6, TimeUnit.SECONDS));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            service.io.submit(() -> { }).get();
            assertEquals("保留原剪贴板",clipboard.getPrimaryClip().getItemAt(0).getText().toString());assertEquals(0,Objects.requireNonNull(folder().listFiles()).length);
        } finally {controller.destroy();}
    }
    @Test public void copyingSameLocalImageRetriesBusyPeerWithoutRepeatingSuccess()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        java.util.concurrent.atomic.AtomicInteger attempts=new java.util.concurrent.atomic.AtomicInteger(),delivered=new java.util.concurrent.atomic.AtomicInteger();
        try(LanNode a=new LanNode(TestPorts.chat(),true,"busy-a","test","甲","",QUIET);
            LanNode b=new LanNode(TestPorts.chat(),true,"busy-b","test","乙","",QUIET)) {
            service.io.submit(()->{}).get();TlsFilePeer.enable(a);TlsFilePeer.enable(b);a.start();b.start();a.probe(LanNode.endpoint("127.0.0.1:"+b.port()));waitFor(()->a.peers().size()==1&&b.peers().size()==1);LanNode.Peer peer=a.peers().get(0);a.verifyPeer(peer);service.node=a;
            service.observe(new ChatService.Observer(){public void changed(){}public void error(String text){}public boolean foreground(){return true;}});
            b.allowClipboardPush=true;b.clipboardReceiver=new LanClipboard.Receiver(){
                public String receive(LanNode.Peer sender,String text,BooleanSupplier authorized){return "OK";}
                public String receiveImage(LanNode.Peer sender,byte[] png,BooleanSupplier authorized){if(attempts.incrementAndGet()==1)return "BUSY";delivered.incrementAndGet();return "OK";}
            };
            ClipboardManager clipboard=service.getSystemService(ClipboardManager.class);clipboard.clearPrimaryClip();service.clipboardSync.setEnabled(peer,true);byte[] image=png(0xffbb7744);
            for(int copy=0;copy<3;copy++) {
                Uri uri=ClipboardImageProvider.store(context,image);clipboard.setPrimaryClip(ClipData.newUri(context.getContentResolver(),"再次复制",uri));service.clipboardSync.readCurrent();
                if(copy==0)waitFor(()->attempts.get()==1);
                else if(copy==1)waitFor(()->delivered.get()==1);
                for(int step=0;step<15;step++){Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));Thread.sleep(20);}
            }
            assertEquals(2,attempts.get());assertEquals(1,delivered.get());
        } finally {service.node=null;controller.destroy();}
    }
    @Test public void revokedImageCallbackKeepsClipboardAndDropsPreparedCopy()throws Exception {
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        try {
            service.getSharedPreferences("settings",0).edit().putBoolean("allow_lan_clipboard_push",true).commit();
            ClipboardManager clipboard=service.getSystemService(ClipboardManager.class);clipboard.setPrimaryClip(ClipData.newPlainText("baseline","撤权后保留"));
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:31000"),"peer","host","发送方","");byte[] image=png(0xff997744);AtomicBoolean authorized=new AtomicBoolean(true);
            CompletableFuture<String> prepared=CompletableFuture.supplyAsync(()->service.clipboardInbox.receiveImage(peer,image,authorized::get));
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);while((!folder().isDirectory()||Objects.requireNonNull(folder().listFiles()).length==0)&&System.nanoTime()<until)Thread.sleep(10);
            authorized.set(false);waitFor(prepared::isDone);assertEquals("REJECTED",prepared.get());service.io.submit(()->{}).get();
            assertEquals("撤权后保留",clipboard.getPrimaryClip().getItemAt(0).getText().toString());assertEquals(0,Objects.requireNonNull(folder().listFiles()).length);
        } finally {controller.destroy();}
    }
}
