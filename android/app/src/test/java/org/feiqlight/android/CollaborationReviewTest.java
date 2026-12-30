package org.feiqlight.android;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.Looper;
import android.text.Spanned;
import android.text.style.BackgroundColorSpan;
import android.view.View;
import android.widget.*;
import java.lang.reflect.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class) @Config(sdk=35)
public class CollaborationReviewTest {
    @Test public void clipboardReasonsDistinguishLockedNotificationsAndLegacyFallback() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        try {
            service.getSharedPreferences("settings", 0).edit().putBoolean("allow_lan_clipboard_push", true).commit();
            KeyguardManager lock = service.getSystemService(KeyguardManager.class);
            shadowOf(lock).setKeyguardLocked(true);
            CompletableFuture<String> locked = CompletableFuture.supplyAsync(
                    () -> service.clipboardInbox.receive(uncheckedPeer(), "合成文本", () -> true));
            awaitResult(locked);
            assertEquals("LOCKED", locked.get());
            shadowOf(lock).setKeyguardLocked(false);
            NotificationManager notifications = service.getSystemService(NotificationManager.class);
            notifications.createNotificationChannel(new NotificationChannel(
                    "messages", "消息", NotificationManager.IMPORTANCE_NONE));
            CompletableFuture<String> blocked = CompletableFuture.supplyAsync(
                    () -> service.clipboardInbox.receive(uncheckedPeer(), "合成文本", () -> true));
            awaitResult(blocked);
            assertEquals("NOTIFY_DISABLED", blocked.get());
            assertEquals("INVALID", service.clipboardInbox.receiveImage(uncheckedPeer(), new byte[45], () -> true));
            Method result = LanClipboard.class.getDeclaredMethod("result", Protocol.Packet.class, String.class);
            result.setAccessible(true);
            Protocol.Packet identity = new Protocol.Packet();
            for (String reason : new String[]{"LOCKED", "NOTIFY_DISABLED", "INVALID", "UNAVAILABLE"}) {
                identity.clipboardReasons = false;
                assertEquals("REJECTED", result.invoke(null, identity, reason));
                identity.clipboardReasons = true;
                assertEquals(reason, result.invoke(null, identity, reason));
                assertFalse(ClipboardInbox.resultText(reason).contains("不支持"));
            }
            identity.clipboardReasons = false;
            assertEquals("DISABLED", result.invoke(null, identity, "DISABLED"));
            assertEquals(ClipboardInbox.resultText("REJECTED"), ClipboardInbox.resultText("future-code"));
        } finally {
            controller.destroy();
        }
    }

    private static LanNode.Peer uncheckedPeer() {
        try { return peer(); }
        catch (Exception error) { throw new AssertionError(error); }
    }

    private static void awaitResult(CompletableFuture<String> task) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!task.isDone() && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle();
            Thread.sleep(10);
        }
        assertTrue(task.isDone());
    }
    private static Object get(Object target,String name)throws Exception {Field f=target.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(target);}
    private static void put(Object target,String name,Object value)throws Exception {Field f=target.getClass().getDeclaredField(name);f.setAccessible(true);f.set(target,value);}
    private static LanNode.Peer peer()throws Exception{return new LanNode.Peer(LanNode.endpoint("127.0.0.1:32000"),"review","host","审查设备","");}
    @Test public void unicodeHighlightUsesOriginalTextOffsets()throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(service,ChatService.class),service.onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create();MainActivity host=ac.get();host.service=service;
        try {
            LanNode.Peer peer=peer();LanNode.Message message=new LanNode.Message();message.number=1;message.time=1;message.text="İx";message.state="已收到";
            service.io.submit(()->{service.store.message(peer,message,false,false);service.publish();}).get(10,TimeUnit.SECONDS);shadowOf(Looper.getMainLooper()).idle();
            GlobalSearchPanel panel=new GlobalSearchPanel(host);panel.queryChanged("x");shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));service.archive.submit(()->{}).get();shadowOf(Looper.getMainLooper()).idle();
            List<?> summaries=(List<?>)get(panel,"summaries");assertEquals(1,summaries.size());Spanned summary=(Spanned)summaries.get(0);
            BackgroundColorSpan[] spans=summary.getSpans(0,summary.length(),BackgroundColorSpan.class);assertEquals(1,spans.length);
            assertEquals("x",summary.subSequence(summary.getSpanStart(spans[0]),summary.getSpanEnd(spans[0])).toString());
        }finally{ac.destroy();sc.destroy();}
    }
    @Test public void recycledMediaRowsReturnPreviewBudgetAndNeverGoBlank()throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(sc.get(),ChatService.class),sc.get().onBind(new Intent()));
        ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).create();MainActivity host=ac.get();host.service=sc.get();
        ChatStore.Conversation conversation=new ChatStore.Conversation();conversation.peer=peer();ConversationBrowser browser=new ConversationBrowser(host,conversation,m->{});
        try {
            @SuppressWarnings("unchecked") List<Object> entries=(List<Object>)get(browser,"entries");Class<?> type=Class.forName("org.feiqlight.android.ConversationBrowser$Entry");Constructor<?> ctor=type.getDeclaredConstructor();ctor.setAccessible(true);
            for(int i=0;i<30;i++){Object entry=ctor.newInstance();Protocol.Attachment file=new Protocol.Attachment(i,"image-"+i+".png",1,1);put(entry,"file",file);put(entry,"uri",Uri.parse("content://missing-fixture/"+i));put(entry,"title",file.name);put(entry,"detail","测试");entries.add(entry);}
            BaseAdapter adapter=(BaseAdapter)get(browser,"adapter");View row=null;LinearLayout parent=new LinearLayout(host);
            for(int i=0;i<30;i++){row=adapter.getView(i,row,parent);assertEquals(1,((FrameLayout)((LinearLayout)row).getChildAt(0)).getChildCount());assertTrue(((Set<?>)get(browser,"previewOwners")).size()<=24);}
            row=adapter.getView(0,row,parent);assertEquals(1,((FrameLayout)((LinearLayout)row).getChildAt(0)).getChildCount());assertEquals(1,((Set<?>)get(browser,"previewOwners")).size());
        }finally{((MediaPreview)get(browser,"media")).close();ac.destroy();sc.destroy();}
    }
    @Test public void staleClipboardIntentCannotDiscardNewerNotification() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        try {
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
            NotificationManager manager = service.getSystemService(NotificationManager.class);
            manager.createNotificationChannel(new NotificationChannel("messages", "消息", NotificationManager.IMPORTANCE_DEFAULT));
            ClipboardInbox inbox = service.clipboardInbox;
            Method notify = ClipboardInbox.class.getDeclaredMethod("notifyPending", LanNode.Peer.class,
                    String.class, java.util.function.BooleanSupplier.class);
            notify.setAccessible(true);
            java.util.function.BooleanSupplier allowed = () -> true;
            assertEquals(true, notify.invoke(inbox, peer(), "上次推送", allowed));
            String old = (String) get(inbox, "pendingToken");
            assertEquals(true, notify.invoke(inbox, peer(), "新内容 English", allowed));
            String current = (String) get(inbox, "pendingToken");
            assertNotEquals(old, current);
            inbox.copyPending(new Intent(ClipboardInbox.COPY).putExtra("clipboard_token", old));
            inbox.copyPending(new Intent(ClipboardInbox.COPY));
            assertEquals(current, get(inbox, "pendingToken"));
            assertNotNull(shadowOf(manager).getNotification(43));
            inbox.copyPending(new Intent(ClipboardInbox.COPY).putExtra("clipboard_token", current));
            ClipboardManager clipboard = service.getSystemService(ClipboardManager.class);
            assertEquals("新内容 English", clipboard.getPrimaryClip().getItemAt(0).getText().toString());
            assertNull(get(inbox, "pendingToken"));
            assertNull(shadowOf(manager).getNotification(43));
        } finally {
            controller.destroy();
        }
    }

    @Test public void blockedMessageChannelRejectsClipboardNotification()throws Exception {
        ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();
        try {
            shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
            service.getSharedPreferences("settings",0).edit().putBoolean("allow_lan_clipboard_push",true).commit();
            NotificationManager manager=service.getSystemService(NotificationManager.class);manager.createNotificationChannel(new NotificationChannel("messages","消息",NotificationManager.IMPORTANCE_NONE));assertTrue(manager.areNotificationsEnabled());
            Method notify=ClipboardInbox.class.getDeclaredMethod("notifyPending",LanNode.Peer.class,String.class,java.util.function.BooleanSupplier.class);notify.setAccessible(true);
            assertEquals(false,notify.invoke(service.clipboardInbox,peer(),"测试文本",(java.util.function.BooleanSupplier)()->true));assertNull(get(service.clipboardInbox,"pendingText"));
        }finally{sc.destroy();}
    }
}
