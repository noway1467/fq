package org.feiqlight.android;

import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadPoolExecutor;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class ChatScrollAndHighlightTest {
    private static void disableAutoConnect() {
        RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0).edit()
                .putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false)
                .putBoolean("dark_mode", false)
                .putBoolean("follow_system_theme", false)
                .commit();
    }

    private static void bind(ChatService service) {
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(service, ChatService.class), service.onBind(new Intent()));
    }

    private static void settle(ChatService service) throws Exception {
        for (int i = 0; i < 4; i++) {
            service.io.submit(() -> { }).get(5, TimeUnit.SECONDS);
            service.archive.submit(() -> { }).get(5, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(80));
        }
    }

    private static void drainNow(ChatService service) throws Exception {
        for (int i = 0; i < 4; i++) {
            service.io.submit(() -> { }).get(5, TimeUnit.SECONDS);
            service.archive.submit(() -> { }).get(5, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
        }
    }

    private static void layout(View view, int width, int height) {
        view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
    }

    private static void snapshot(View view, String name) throws Exception {
        String previewDir = System.getProperty("feiq.previewDir");
        if (previewDir == null || previewDir.isEmpty()) return;
        java.io.File dir = new java.io.File(previewDir);
        assertTrue(dir.isDirectory() || dir.mkdirs());
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        try {
            view.draw(new Canvas(bitmap));
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(new java.io.File(dir, name + ".png"))) {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
            }
        } finally {
            bitmap.recycle();
        }
    }

    private static List<View> descendants(View root) {
        List<View> all = new ArrayList<>();
        all.add(root);
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) all.addAll(descendants(group.getChildAt(i)));
        }
        return all;
    }

    @Test
    public void longChatShowsBothDirectionsAndReloadsOldPreviewsWhenScrolling() throws Exception {
        disableAutoConnect();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"), "photos", "host", "图片", "");
        try {
            File source = new File(service.getCacheDir(), "image.png");
            Bitmap bitmap = Bitmap.createBitmap(128, 80, Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.BLUE);
            try (FileOutputStream stream = new FileOutputStream(source)) {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream));
            } finally {
                bitmap.recycle();
            }
            List<LanNode.Message> rows = new ArrayList<>();
            for (int i = 0; i < 26; i++) {
                LanNode.Message message = new LanNode.Message();
                message.number = i + 1;
                message.time = System.currentTimeMillis() + i;
                message.text = "";
                message.outgoing = i != 25;
                message.state = message.outgoing ? "已送达" : "已保存";
                message.files.add(new Protocol.Attachment(0, "图片 " + i + ".png", source.length(), 0));
                if (i == 24) message.files.add(new Protocol.Attachment(1, "second.JPG", source.length(), 0));
                rows.add(message);
            }
            service.io.submit(() -> {
                service.store.message(peer, rows.get(0), false, false);
                service.publish();
            }).get(5, TimeUnit.SECONDS);
            bind(service);
            try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity a = ac.get();
                settle(service);
                a.open(peer.id());
                settle(service);
                service.remove(a);
                for (LanNode.Message message : rows) {
                    for (Protocol.Attachment file : message.files) {
                        String key = ChatService.fileKey(peer.id(), message.number, file.id, message.outgoing);
                        a.chatFiles.put(key, Uri.fromFile(source));
                    }
                }
                a.messageListUi.renderMessages(rows);
                layout(a.root, 786, 1704);
                ThreadPoolExecutor worker = (ThreadPoolExecutor) UiTestSupport.field(a.media, "worker");
                assertEquals("定位前抢先解码了顶部旧图", 0, worker.getTaskCount());
                ChatRow oldest = a.chatRows.get("1:true");
                int rowHeight = oldest.row.getHeight();
                assertTrue("离屏单图提前创建了状态和时间标签", oldest.progress.isEmpty());
                assertFalse(descendants(oldest.bubble).stream().anyMatch(view -> view instanceof TextView));
                a.scroll.getViewTreeObserver().dispatchOnPreDraw();
                int bottom = a.messages.getHeight() - a.scroll.getHeight();
                assertTrue(bottom > 0);
                for (int offset : new int[]{bottom, 0, bottom}) {
                    a.scroll.scrollTo(0, offset);
                    a.scroll.getViewTreeObserver().dispatchOnPreDraw();
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
                    worker.submit(() -> { }).get(10, TimeUnit.SECONDS);
                    shadowOf(Looper.getMainLooper()).idle();
                    layout(a.root, 786, 1704);
                    assertEquals(offset, a.scroll.getScrollY());
                    assertEquals("首次显示标签改变了图片行高", rowHeight, oldest.row.getHeight());
                    if (offset == 0) {
                        assertEquals("单图进度与保存勾选各绑定一次", 2, oldest.progress.size());
                        assertTrue(a.fileProgressViews.containsAll(oldest.progress));
                        assertTrue(descendants(oldest.bubble).stream().anyMatch(view ->
                                "消息操作：复制、转发、引用、删除、删除文件、多选".equals(view.getContentDescription())));
                    }
                    assertEquals("旧图占满额度后新图片退成文件卡", 27, descendants(a.messages).stream()
                            .filter(v -> v instanceof MediaPreview.Picture).count());
                    assertTrue(descendants(a.messages).stream().filter(v -> v instanceof MediaPreview.Picture
                            && ((MediaPreview.Picture) v).getDrawable() != null).count() <= 24);
                    for (String key : offset == 0 ? new String[]{"1:true"} : new String[]{"25:true", "26:false"}) {
                        long ready = descendants(a.chatRows.get(key).bubble).stream()
                                .filter(v -> v instanceof MediaPreview.Picture && ((MediaPreview.Picture) v).getDrawable() != null)
                                .count();
                        assertEquals("可见图片没有解码 " + key, key.equals("25:true") ? 2 : 1, ready);
                    }
                }
                snapshot(a.root, "long-chat-photos");
                int contentHeight = a.messages.getHeight();
                a.open("");
                assertTrue(((java.util.Set<?>) UiTestSupport.field(a.media, "recent")).isEmpty());

                // 在真实大屏窗口下验证同屏超过 24 张图片时不会互相淘汰或重复解码。
                String qualifiers = RuntimeEnvironment.getQualifiers();
                int tall = contentHeight + 1200;
                try {
                    RuntimeEnvironment.setQualifiers("w393dp-h" + ((tall + 1) / 2) + "dp-xhdpi");
                    try (ActivityController<MainActivity> tallAc = Robolectric.buildActivity(MainActivity.class).setup()) {
                        MainActivity wide = tallAc.get();
                        settle(service);
                        wide.open(peer.id());
                        settle(service);
                        service.remove(wide);
                        for (LanNode.Message message : rows) {
                            for (Protocol.Attachment file : message.files) {
                                String key = ChatService.fileKey(peer.id(), message.number, file.id, message.outgoing);
                                wide.chatFiles.put(key, Uri.fromFile(source));
                            }
                        }
                        wide.messageListUi.renderMessages(rows);
                        layout(wide.root, 786, tall);
                        wide.scroll.getViewTreeObserver().dispatchOnPreDraw();
                        ThreadPoolExecutor wideWorker = (ThreadPoolExecutor) UiTestSupport.field(wide.media, "worker");
                        wideWorker.submit(() -> { }).get(10, TimeUnit.SECONDS);
                        shadowOf(Looper.getMainLooper()).idle();
                        assertTrue(wide.scroll.getHeight() >= contentHeight);
                        long loaded = wideWorker.getTaskCount();
                        layout(wide.root, 786, tall - 100);
                        assertEquals("同屏可见图片互相淘汰", loaded, wideWorker.getTaskCount());
                        assertEquals(27, descendants(wide.messages).stream().filter(v -> v instanceof MediaPreview.Picture
                                && ((MediaPreview.Picture) v).getDrawable() != null).count());
                        wide.open("");
                        assertTrue(((java.util.Set<?>) UiTestSupport.field(wide.media, "recent")).isEmpty());
                    }
                } finally {
                    RuntimeEnvironment.setQualifiers(qualifiers);
                }
            }
        } finally {
            sc.destroy();
        }
    }

    @Test
    public void scrollBottomButtonAppearsWhenScrolledUpShowsUnseenAndJumpsToBottom() throws Exception {
        disableAutoConnect();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"), "scrollpeer", "host", "测试联系人", "");
        try {
            service.io.submit(() -> {
                for (int i = 1; i <= 40; i++) {
                    LanNode.Message message = new LanNode.Message();
                    message.number = i;
                    message.outgoing = i % 2 == 0;
                    message.time = 1000L * i;
                    message.state = message.outgoing ? "已送达" : "";
                    message.text = "第 " + i + " 条聊天记录，用来撑开足够的可滚动内容高度。";
                    service.store.message(peer, message, false, false);
                }
                service.publish();
            }).get(5, TimeUnit.SECONDS);
            bind(service);
            try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity = ac.get();
                settle(service);
                activity.open(peer.id());
                settle(service);
                layout(activity.root, 786, 1704);
                activity.scroll.getViewTreeObserver().dispatchOnPreDraw();

                int maxScroll = activity.messages.getHeight() - activity.scroll.getHeight();
                assertTrue("消息列表高度不足以产生滚动", maxScroll > activity.scroll.getHeight());
                assertEquals(maxScroll, activity.scroll.getScrollY());
                assertNotNull(activity.scrollToBottom);
                assertEquals(View.INVISIBLE, activity.scrollToBottom.getVisibility());

                // 向上滚动至顶部，回到底部按钮应显示且尺寸满足触控要求。
                activity.scroll.scrollTo(0, 0);
                layout(activity.root, 786, 1704);
                assertEquals(View.VISIBLE, activity.scrollToBottom.getVisibility());
                assertTrue(activity.scrollToBottom.getWidth() >= activity.dp(48));
                assertTrue(activity.scrollToBottom.getHeight() >= activity.dp(48));
                assertEquals("回到聊天底部", activity.scrollToBottom.getContentDescription());

                // 停留在旧消息位置时收到新来消息，不抢滚并累计未读角标。
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
                service.io.submit(() -> {
                    LanNode.Message incoming = new LanNode.Message();
                    incoming.number = 41;
                    incoming.outgoing = false;
                    incoming.time = 41000L;
                    incoming.text = "向上浏览时到达的新消息";
                    service.store.message(peer, incoming, false, false);
                    service.publish();
                }).get(5, TimeUnit.SECONDS);
                settle(service);
                layout(activity.root, 786, 1704);
                activity.scroll.getViewTreeObserver().dispatchOnPreDraw();
                assertEquals(0, activity.scroll.getScrollY());
                assertEquals(View.VISIBLE, activity.scrollToBottom.getVisibility());
                assertEquals(1, activity.scrollToBottom.unseenCount());
                assertEquals("回到聊天底部，1 条新消息", activity.scrollToBottom.getContentDescription());
                snapshot(activity.root, "android-scroll-bottom-light");

                // 切换夜间模式后仍保持滚在上方，且按钮继续可见。
                RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0)
                        .edit().putBoolean("dark_mode", true).putBoolean("follow_system_theme", false).commit();
                activity.rerenderPreservingState();
                settle(service);
                layout(activity.root, 786, 1704);
                activity.scroll.getViewTreeObserver().dispatchOnPreDraw();
                assertEquals(0, activity.scroll.getScrollY());
                assertEquals(View.VISIBLE, activity.scrollToBottom.getVisibility());
                assertEquals(1, activity.scrollToBottom.unseenCount());
                android.graphics.Rect buttonBounds = new android.graphics.Rect();
                assertTrue("换主题后按钮必须实际位于可见区域",
                        activity.scrollToBottom.getGlobalVisibleRect(buttonBounds));
                assertTrue("按钮宽度必须已完成布局", buttonBounds.width() >= activity.dp(48));
                snapshot(activity.root, "android-scroll-bottom-dark");

                // 点击按钮回到最底部、清零未读角标并隐藏按钮。
                activity.scrollToBottom.performClick();
                for (int step = 0; step < 8; step++) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(60));
                    activity.scroll.computeScroll();
                }
                int nextMax = activity.messages.getHeight() - activity.scroll.getHeight();
                assertEquals(nextMax, activity.scroll.getScrollY());
                assertEquals(0, activity.scrollToBottom.unseenCount());
                assertEquals(View.INVISIBLE, activity.scrollToBottom.getVisibility());

                // 定位已排入绘制回调时，内容视图仍可能先被移除。
                activity.messageListUi.scrollToLatest();
                activity.scroll.removeAllViews();
                activity.scroll.getViewTreeObserver().dispatchOnPreDraw();
                assertEquals(View.INVISIBLE, activity.scrollToBottom.getVisibility());
            }
        } finally {
            sc.destroy();
            assertTrue(service.io.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void quoteClickHighlightsFullRowWithTranslucentBlueAndFadesOutAfterTwoSeconds() throws Exception {
        disableAutoConnect();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:32425"), "quotepeer", "host", "引用联系人", "");
        try {
            service.io.submit(() -> {
                for (int i = 1; i <= 30; i++) {
                    LanNode.Message message = new LanNode.Message();
                    message.number = i;
                    message.outgoing = i % 2 == 1;
                    message.time = 1000L * i;
                    message.state = message.outgoing ? "已送达" : "";
                    message.text = "历史消息 #" + i;
                    if (i == 30) {
                        message.replyPacket = 3;
                        message.replyOutgoing = true;
                        message.replySender = "我";
                        message.replyPreview = "历史消息 #3";
                    } else if (i == 29) {
                        message.replyPacket = 4;
                        message.replyOutgoing = false;
                        message.replySender = "引用联系人";
                        message.replyPreview = "历史消息 #4";
                    }
                    service.store.message(peer, message, false, false);
                }
                service.publish();
            }).get(5, TimeUnit.SECONDS);
            bind(service);
            try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity = ac.get();
                settle(service);
                activity.open(peer.id());
                settle(service);
                layout(activity.root, 786, 1704);
                activity.scroll.getViewTreeObserver().dispatchOnPreDraw();

                View bubble30 = activity.messageViews.get("30:false");
                assertNotNull(bubble30);
                View quoteView = descendants(bubble30).stream()
                        .filter(v -> v instanceof TextView && ((TextView) v).getText().toString().contains("历史消息 #3"))
                        .map(v -> (View) v.getParent())
                        .findFirst()
                        .orElseThrow();
                quoteView.performClick();
                drainNow(service);
                layout(activity.root, 786, 1704);
                activity.scroll.getViewTreeObserver().dispatchOnPreDraw();
                layout(activity.root, 786, 1704);
                snapshot(activity.root, "android-quote-highlight-light");

                assertEquals("3:true", activity.locatedMessage);
                View targetBubble = activity.messageViews.get("3:true");
                LinearLayout targetRow = activity.chatRows.get("3:true").row;
                LinearLayout otherRow = activity.chatRows.get("4:false").row;
                assertNull("定位高亮不应在气泡上绘制矩形前景色边框", targetBubble.getForeground());
                assertEquals("高亮行应铺满视口整行宽度", activity.scroll.getWidth(), targetRow.getWidth());
                assertTrue(targetRow.getBackground() instanceof ColorDrawable);
                int color = ((ColorDrawable) targetRow.getBackground()).getColor();
                assertEquals(Color.red(activity.BLUE), Color.red(color));
                assertEquals(Color.green(activity.BLUE), Color.green(color));
                assertEquals(Color.blue(activity.BLUE), Color.blue(color));
                assertEquals("引用定位要明显强于多选底色", 82, Color.alpha(color));
                assertNull(otherRow.getBackground());

                // 1 秒内保持高亮。
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000));
                assertEquals("3:true", activity.locatedMessage);
                assertTrue(targetRow.getBackground() instanceof ColorDrawable);

                // 约 2 秒后自动淡出并清除。
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1200));
                assertNull(activity.locatedMessage);
                assertNull(targetRow.getBackground());

                // 连续点击不同引用时，前一条高亮立即清除，新目标获得完整 2 秒高亮。
                quoteView.performClick();
                drainNow(service);
                activity.scroll.getViewTreeObserver().dispatchOnPreDraw();
                assertEquals("3:true", activity.locatedMessage);
                assertTrue(targetRow.getBackground() instanceof ColorDrawable);

                View bubble29 = activity.messageViews.get("29:true");
                View quoteView2 = descendants(bubble29).stream()
                        .filter(v -> v instanceof TextView && ((TextView) v).getText().toString().contains("历史消息 #4"))
                        .map(v -> (View) v.getParent())
                        .findFirst()
                        .orElseThrow();
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(800));
                quoteView2.performClick();
                drainNow(service);
                activity.scroll.getViewTreeObserver().dispatchOnPreDraw();
                assertEquals("4:false", activity.locatedMessage);
                assertNull(targetRow.getBackground());
                assertTrue(otherRow.getBackground() instanceof ColorDrawable);

                // 进入多选时取消定位高亮，多选行显示整行背景且无气泡矩形前景色边框。
                LanNode.Message msg5 = activity.messageRows.stream().filter(m -> m.number == 5).findFirst().orElseThrow();
                activity.messageActionsUi.beginMessageSelection(msg5);
                assertNull(activity.locatedMessage);
                assertNull(otherRow.getBackground());
                View marked = activity.chatRows.get("5:true").row;
                assertTrue(marked.getBackground() instanceof ColorDrawable);
                assertEquals("多选沿用原底色", 42, Color.alpha(((ColorDrawable) marked.getBackground()).getColor()));
                assertNull(activity.messageViews.get("5:true").getForeground());
            }
        } finally {
            sc.destroy();
            assertTrue(service.io.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void zeroTimestampMessagesHideEpochDateAndClockWhileKeepingStatus() throws Exception {
        disableAutoConnect();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:32429"), "zerotime", "host", "空时间测试", "");
        try {
            service.io.submit(() -> {
                LanNode.Message imported = new LanNode.Message();
                imported.number = 1;
                imported.outgoing = true;
                imported.time = 0;
                imported.state = "已导入记录";
                imported.text = "无时间历史记录";
                service.store.message(peer, imported, false, false);
                service.publish();
            }).get(5, TimeUnit.SECONDS);
            bind(service);
            try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity = ac.get();
                settle(service);
                activity.open(peer.id());
                settle(service);
                layout(activity.root, 786, 1704);
                activity.scroll.getViewTreeObserver().dispatchOnPreDraw();

                assertEquals("", ChatMessageListUi.dayKey(0));
                assertEquals("", ChatMessageListUi.dayLabel(0));
                for (View view : descendants(activity.messages)) {
                    if (view instanceof TextView) {
                        String text = ((TextView) view).getText().toString();
                        assertFalse("零时间不应展示 1970 日期：" + text, text.contains("1970"));
                    }
                }
                View bubble = activity.messageViews.get("1:true");
                assertNotNull(bubble);
                boolean foundStatus = false;
                for (View view : descendants(bubble)) {
                    if (view instanceof TextView) {
                        String text = ((TextView) view).getText().toString();
                        if (text.contains("已导入记录")) {
                            foundStatus = true;
                            assertFalse("零时间气泡不应带 08:00/00:00 假时钟：" + text,
                                    text.contains("08:00") || text.contains("00:00"));
                            assertTrue("应保留消息菜单入口", text.contains("···"));
                        }
                    }
                }
                assertTrue("零时间消息应保留状态文本", foundStatus);
            }
        } finally {
            sc.destroy();
            assertTrue(service.io.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
