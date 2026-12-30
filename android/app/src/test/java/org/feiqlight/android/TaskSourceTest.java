package org.feiqlight.android;

import android.app.Dialog;
import android.content.*;
import android.graphics.*;
import android.os.Looper;
import android.os.SystemClock;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import org.feiqlight.android.core.*;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowToast;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w393dp-h750dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class TaskSourceTest {
    @Test public void resumeSummaryKeepsMixedResultsAcrossPages() {
        ResumeProgress batch = new ResumeProgress();
        for (int i = 0; i < 5001; i++) batch.add("file" + i, i != 4);
        batch.update("file0", new ChatService.FileProgress(100, "已保存", null));
        batch.update("file1", new ChatService.FileProgress(10, "接收中", null));
        batch.update("file2", new ChatService.FileProgress(0, "已拒绝", null));
        batch.update("file5000", new ChatService.FileProgress(25, "连接已断开", null));
        assertEquals("本次接收 1 / 5001 · 失败 2 · 已停止 1", batch.summary());
        batch.update("file5000", new ChatService.FileProgress(100, "已保存", null));
        assertEquals("本次接收 2 / 5001 · 失败 1 · 已停止 1", batch.summary());
        batch.clear();
        assertEquals("", batch.summary());
    }
    static final class Fixture implements AutoCloseable {
        final ServiceController<ChatService> serviceController;
        final ActivityController<MainActivity> activityController;
        final ChatService service;
        final MainActivity activity;
        final ChatStore store;
        final ExecutorService io;
        Fixture()throws Exception {
            Context context=RuntimeEnvironment.getApplication();
            context.getSharedPreferences("settings",0).edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).putBoolean(ReceivedStorage.AUTO,false).putInt("concurrent_receive_limit",1).commit();
            serviceController=Robolectric.buildService(ChatService.class).create();service=serviceController.get();
            service.networkFactory=manager->new LanNetwork(manager,Collections::emptyList);
            settle(service);store=(ChatStore)field(service,"store");io=(ExecutorService)field(service,"io");
            Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(context,ChatService.class),service.onBind(new Intent()));
            activityController=Robolectric.buildActivity(MainActivity.class).setup();activity=activityController.get();settle(service);
        }
        void contacts(LanNode.Peer... peers)throws Exception {
            List<ChatStore.Conversation> contacts=io.submit(()->{store.peers(Arrays.asList(peers));return store.conversations();}).get(5,TimeUnit.SECONDS);
            setField(service,"conversations",contacts);
        }
        void show()throws Exception {settle(service);invoke(activity,"showTasks",new Class<?>[0]);settle(service);}
        void show(String key)throws Exception {settle(service);invoke(activity,"showTasks",new Class<?>[]{String.class},key);settle(service);}
        void awaitPages() throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (activity.loadingTasks && System.nanoTime() < deadline) {
                service.archive.submit(() -> {}).get(5, TimeUnit.SECONDS);
                io.submit(() -> {}).get(5, TimeUnit.SECONDS);
                Shadows.shadowOf(Looper.getMainLooper()).idle();
            }
            assertFalse("翻页请求未结束", activity.loadingTasks);
        }
        Dialog dialog()throws Exception {return (Dialog)field(activity,"tasksDialog");}
        BaseAdapter adapter()throws Exception {return (BaseAdapter)field(activity,"taskAdapter");}
        LinearLayout sources()throws Exception {return (LinearLayout)field(adapter(),"sourceItems");}
        EditText input()throws Exception {return (EditText)field(adapter(),"input");}
        void rows(ChatStore.FileTask... rows)throws Exception {
            // 排空上一操作的真实数据库刷新，再注入仅用于筛选/布局的内存夹具。
            settle(service);
            for(ChatStore.FileTask row:rows)if(!row.message.outgoing)row.stored=new ReceivedStorage(service).exists(row.guestFile!=null?row.guestFile:service.receivedFile(row.peer,row.message.number,row.file));
            setField(adapter(),"all",new ArrayList<>(Arrays.asList(rows)));
            ((android.os.Handler)field(adapter(),"clockHandler")).removeCallbacks((Runnable)field(adapter(),"storageRefresh"));refresh(adapter());
        }
        void pick(String key)throws Exception {View pick=sources().findViewWithTag("task-source:"+key);assertNotNull("来源缺失："+key,pick);assertTrue(pick.performClick());}
        void search(String text)throws Exception {
            assertEquals(View.VISIBLE,input().getVisibility());input().requestFocus();input().setText(text);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150));
        }
        View menu() throws Exception {
            View trigger = findDescription(dialog().getWindow().getDecorView(), I18n.t("传输任务操作"));
            assertTrue(trigger.performClick());
            return ShadowDialog.getLatestDialog().getWindow().getDecorView();
        }
        void state(ChatStore.FileTask item,int percent,String state,LanNode.Transfer task)throws Exception {progress(service).put(ChatService.fileKey(item.peer,item.message.number,item.file.id,item.message.outgoing),new ChatService.FileProgress(percent,state,task));}
        LinearLayout taskRow(int index)throws Exception {return (LinearLayout)adapter().getView(index,null,findDescription(dialog().getWindow().getDecorView(),"传输任务列表") instanceof ViewGroup?(ViewGroup)findDescription(dialog().getWindow().getDecorView(),"传输任务列表"):null);}
        @Override public void close()throws Exception {
            Dialog latest=ShadowDialog.getLatestDialog();if(latest!=null&&latest.isShowing())latest.dismiss();
            Dialog tasks=dialog();if(tasks!=null)tasks.dismiss();activityController.close();serviceController.destroy();
            for(String executor:new String[]{"io","discovery","archive","transferWorker","receiveWorker"})assertTrue("测试队列未退出："+executor,((ExecutorService)field(service,executor)).awaitTermination(5,TimeUnit.SECONDS));
        }
    }

    @Test public void queueMenuUsesScopeAndDistinctActionIcons() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer peer = peer("menu", "电脑");
            f.contacts(peer);
            f.show();
            ChatStore.FileTask active = file(peer.id(), 1, "接收中.txt", 100);
            ChatStore.FileTask failed = file(peer.id(), 2, "中断.txt", 200);
            f.state(active, 25, "接收中 · 点击取消", new LanNode.Transfer());
            f.state(failed, 10, "连接中断 · 点击重试", null);
            f.rows(active, failed);
            View menu = f.menu();
            assertNotNull(findButton(menu, "继续全部接收"));
            assertNotNull(findButton(menu, "暂停全部接收"));
            Button management = menu.findViewWithTag("管理失败项");
            assertNotNull(management);
            assertEquals("管理失败项 (1)", management.getText());
            Button cancel = findButton(menu, "取消未完成任务");
            assertEquals(0xffd24e54, cancel.getCurrentTextColor());
            LinearLayout options = (LinearLayout) cancel.getParent();
            View divider = options.getChildAt(options.indexOfChild(cancel) - 1);
            assertEquals(f.activity.dp(1), divider.getLayoutParams().height);
            assertEquals("作用于当前筛选范围", ((TextView) options.getChildAt(0)).getText());
            ShadowDialog.getLatestDialog().dismiss();
            findButton(f.dialog().getWindow().getDecorView(), "已完成").performClick();
            f.menu();
            assertTrue(GuestRecoveryTest.hasText(ShadowDialog.getLatestDialog(), "当前筛选范围内没有可批量处理的任务"));
            String[] labels = {"继续全部接收", "暂停全部接收", "管理失败项 (2)", "取消未完成任务", "打开文件", "打开方式", "查看所在会话"};
            String[] icons = {"play", "pause", "alert", "close", "open", "apps", "chat"};
            for (int i = 0; i < labels.length; i++) assertEquals(icons[i], MenuIcon.iconFor(labels[i]));
            assertEquals("alert", MenuIcon.iconFor("查看待重试失败项"));
        }
    }

    @Test public void openingTaskQueriesProviderOffMainAndDropsClosedDialogResult()throws Exception {
        try(Fixture fixture=new Fixture()) {
            fixture.show();ChatStore.FileTask item=file("guest",41,"saved.txt",1234);
            item.guestFile=new File(fixture.activity.getCacheDir(),"task-document");item.stored=true;
            TaskAdapter adapter=(TaskAdapter)fixture.adapter();adapter.all=Collections.singletonList(item);adapter.refresh();
            LinearLayout row=fixture.taskRow(0);fixture.dialog().addContentView(row,new ViewGroup.LayoutParams(-1,-2));
            IconButton open = (IconButton) ((LinearLayout) row.findViewWithTag("task-actions")).getChildAt(0);
            assertEquals("打开", open.getContentDescription());
            String authority="feiq.task.thread";android.net.Uri tree=android.provider.DocumentsContract.buildTreeDocumentUri(authority,"root");
            android.net.Uri document=android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,"file");
            CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1),returned=new CountDownLatch(1);AtomicBoolean onMain=new AtomicBoolean();
            ContentProvider provider=new ContentProvider(){
                public boolean onCreate(){return true;}
                public android.database.Cursor query(android.net.Uri uri,String[] columns,String where,String[] args,String order){
                    onMain.set(Looper.myLooper()==Looper.getMainLooper());entered.countDown();
                    try {if(!onMain.get())assertTrue(release.await(5,TimeUnit.SECONDS));}
                    catch(InterruptedException error){throw new AssertionError(error);}
                    android.database.MatrixCursor cursor=new android.database.MatrixCursor(columns);cursor.addRow(new String[]{"file","text/plain"});returned.countDown();return cursor;
                }
                public String getType(android.net.Uri uri){return "text/plain";}
                public android.net.Uri insert(android.net.Uri uri,ContentValues values){throw new UnsupportedOperationException();}
                public int delete(android.net.Uri uri,String where,String[] args){throw new UnsupportedOperationException();}
                public int update(android.net.Uri uri,ContentValues values,String where,String[] args){throw new UnsupportedOperationException();}
            };
            android.content.pm.ProviderInfo info=new android.content.pm.ProviderInfo();info.authority=authority;info.exported=true;provider.attachInfo(fixture.activity,info);
            org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority,provider);
            android.content.pm.ResolveInfo resolve=new android.content.pm.ResolveInfo();resolve.providerInfo=info;Shadows.shadowOf(fixture.activity.getPackageManager()).addResolveInfoForIntent(new Intent(android.provider.DocumentsContract.PROVIDER_INTERFACE),resolve);
            fixture.activity.getSharedPreferences("received_locations",0).edit().putString(item.guestFile.getName(),document.toString()).putString(item.guestFile.getName()+".tree",tree.toString()).commit();
            try {
                open.performClick();
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertFalse("SAF 查询进入主线程", onMain.get());
                ChatStore.FileTask other = file("guest", 42, "other.txt", 1235);
                other.guestFile = new File(fixture.activity.getCacheDir(), "other-document");
                other.stored = true;
                adapter.all = Collections.singletonList(other);
                adapter.refresh();
                assertSame(row, adapter.getView(0, row, adapter.rows));
                assertEquals(TaskPageQuery.taskKey(other), open.getTag());
            } finally {
                release.countDown();
            }
            assertTrue(returned.await(5,TimeUnit.SECONDS));java.util.concurrent.ForkJoinPool.commonPool().awaitQuiescence(5,TimeUnit.SECONDS);Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertNull("行复用后仍打开旧文件", Shadows.shadowOf(fixture.activity).getNextStartedActivity());
            adapter.all = Collections.singletonList(item);
            adapter.refresh();
            adapter.getView(0, row, adapter.rows);
            open.performClick();
            fixture.dialog().dismiss();
            assertTrue(java.util.concurrent.ForkJoinPool.commonPool().awaitQuiescence(5, TimeUnit.SECONDS));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertNull("关闭任务页后仍打开文件",Shadows.shadowOf(fixture.activity).getNextStartedActivity());
        }
    }

    @Test public void failedRetriesSpanPagesAndDismissOnlyTheChosenBatch() throws Exception {
        for (boolean dark : new boolean[]{false, true}) {
            RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0).edit()
                    .putBoolean("dark_mode", dark).putString(I18n.KEY, dark ? I18n.EN : I18n.ZH).commit();
            try (Fixture f = new Fixture()) {
                LanNode.Peer peer = peer("retry-pages-" + dark, "跨页 English 设备");
                f.contacts(peer);
                f.io.submit(() -> {
                    for (int packet = 1; packet <= 6; packet++) {
                        LanNode.Message batch = file(peer.id(), packet, packet + "-0.txt", packet).message;
                        for (int i = 1; i < 20; i++) {
                            batch.files.add(new Protocol.Attachment(i, packet + "-" + i + "-混合列表测试文件.pdf", 1, 1));
                        }
                        if (packet == 1) {
                            batch.outgoing = true;
                            SendRetry.MANUAL.set(batch, "设备信任已撤销，未确认送达");
                        }
                        f.store.message(peer, batch, false, false);
                        if (packet == 1) {
                            f.store.transfer(ChatService.fileKey(peer.id(), 1, 0, true), peer.id(), 1, 100, "对方已校验保存");
                        } else if (packet <= 4) {
                            for (int i = packet == 4 ? 10 : 0; i < 20; i++) {
                                String key = ChatService.fileKey(peer.id(), packet, i, false);
                                f.store.transfer(key, peer.id(), packet, 20, "连接已断开", false, ReceiveRetry.INTERRUPTED);
                            }
                        }
                    }
                }).get(5, TimeUnit.SECONDS);
                f.show("peer:" + peer.id());
                TaskAdapter tasks = f.activity.taskAdapter;
                assertEquals(50, tasks.items.size());
                assertEquals(View.VISIBLE, tasks.quickRetryFailed.getVisibility());
                assertEquals(I18n.tf("重试失败 ({0})", 51), tasks.quickRetryFailed.getText().toString());
                View menu = f.menu();
                settle(f.service);
                Button failures = menu.findViewWithTag("管理失败项");
                assertEquals(I18n.tf("管理失败项 ({0})", 51), failures.getText().toString());
                assertNull(findButton(menu, I18n.t("只重试当前列表中的失败项")));
                measure(menu, 786, 1500);
                preview(menu, "transfer-queue-" + (dark ? "dark" : "light") + ".png");
                ShadowDialog.getLatestDialog().dismiss();
                tasks.turnPage(1);
                f.awaitPages();
                assertEquals(I18n.tf("重试失败 ({0})", 51), tasks.quickRetryFailed.getText().toString());
                int observers = f.service.observers.size();
                tasks.quickRetryFailed.performClick();
                settle(f.service);
                Dialog sheet = ShadowDialog.getLatestDialog();
                View decor = sheet.getWindow().getDecorView();
                assertTrue(findDescription(decor, I18n.t("下一页")).performClick());
                measure(decor, 786, 1500);
                preview(decor, "failed-retries-" + (dark ? "dark" : "light") + ".png");
                View dismiss = decor.findViewWithTag("dismiss:out:" + peer.id() + "/1");
                assertNotNull(dismiss);
                assertTrue(dismiss.performClick());
                settle(f.service);
                assertEquals("已取消发送", f.store.findMessage(peer.id(), 1, true).state);
                assertEquals("对方已校验保存", f.store.transfer(ChatService.fileKey(peer.id(), 1, 0, true)).state);
                assertEquals(I18n.tf("重试失败 ({0})", 50), tasks.quickRetryFailed.getText().toString());
                String incoming = ChatService.fileKey(peer.id(), 4, 10, false);
                Protocol.Attachment attachment = f.store.findMessage(peer.id(), 4, false).files.get(10);
                File target = f.service.receivedFile(peer.id(), 4, attachment);
                File partial = LanNode.partialFile(f.store.findPeer(peer.id()), 4, attachment, target);
                Files.createDirectories(partial.toPath().getParent());
                Files.write(partial.toPath(), new byte[]{42});
                f.io.submit(() -> f.store.getWritableDatabase().execSQL(
                        "CREATE TEMP TRIGGER fail_cancel BEFORE INSERT ON transfer_states "
                        + "BEGIN SELECT RAISE(ABORT,'cancel failed'); END")).get();
                assertTrue(decor.findViewWithTag("dismiss:in:" + incoming).performClick());
                settle(f.service);
                assertEquals(ReceiveRetry.INTERRUPTED, f.store.transfer(incoming).retryPolicy);
                assertTrue(partial.isFile());
                f.io.submit(() -> f.store.getWritableDatabase().execSQL("DROP TRIGGER fail_cancel")).get();
                assertTrue(decor.findViewWithTag("dismiss:in:" + incoming).performClick());
                settle(f.service);
                assertEquals(ReceiveRetry.STOPPED, f.store.transfer(incoming).retryPolicy);
                assertFalse(partial.exists());
                sheet.dismiss();
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                assertEquals(observers, f.service.observers.size());
                f.search("6-0.txt");
                f.awaitPages();
                assertEquals(View.GONE, tasks.quickRetryFailed.getVisibility());
            } finally {
                I18n.setLanguage(I18n.ZH);
            }
        }
    }

    @Test public void rapidPageClicksDuringReloadUseEachPageBoundary() throws Exception {
        try (Fixture fixture = new Fixture()) {
            LanNode.Peer sender = peer("rapid", "连续翻页");
            fixture.contacts(sender);
            fixture.io.submit(() -> {
                for (int packet = 6; packet > 0; packet--) {
                    LanNode.Message batch = file(sender.id(), packet, packet + "-0.txt", packet).message;
                    for (int index = 1; index < 20; index++) {
                        batch.files.add(new Protocol.Attachment(index, packet + "-" + index + ".txt", 1, 1));
                    }
                    fixture.store.message(sender, batch, false, false);
                }
            }).get(5, TimeUnit.SECONDS);
            fixture.show();
            TaskAdapter tasks = (TaskAdapter) fixture.adapter();
            assertEquals("6-0.txt", tasks.items.get(0).file.name);
            fixture.activity.loadTaskRows();
            assertTrue(fixture.activity.loadingTasks);
            tasks.next.performClick();
            assertTrue(tasks.previous.isEnabled());
            tasks.next.performClick();
            fixture.awaitPages();
            assertEquals("连点两次应到第三页", "1-0.txt", tasks.items.get(0).file.name);
            assertEquals(20, tasks.getCount());
            assertTrue(tasks.count.getText().toString().startsWith("第 3 页"));
            assertFalse(tasks.next.isEnabled());
            tasks.previous.performClick();
            tasks.previous.performClick();
            fixture.awaitPages();
            assertEquals("6-0.txt", tasks.items.get(0).file.name);
            assertFalse(tasks.previous.isEnabled());
            tasks.next.performClick();
            tasks.next.performClick();
            tasks.previous.performClick();
            fixture.awaitPages();
            assertEquals("4-10.txt", tasks.items.get(0).file.name);
            assertTrue(tasks.count.getText().toString().startsWith("第 2 页"));
            tasks.next.performClick();
            tasks.next.performClick();
            fixture.awaitPages();
            assertEquals("超过末页时停在最后一页", "1-0.txt", tasks.items.get(0).file.name);
            assertFalse(tasks.next.isEnabled());
            tasks.previous.performClick();
            tasks.previous.performClick();
            findButton(fixture.dialog().getWindow().getDecorView(), "已完成").performClick();
            fixture.awaitPages();
            assertEquals(0, tasks.getCount());
            assertEquals(View.GONE, tasks.previous.getVisibility());
            assertEquals(View.GONE, tasks.next.getVisibility());
            assertEquals("当前筛选下没有传输任务", tasks.empty.getText());
        }
    }

    @Test public void indexedPagesAndAdapterWith5020Attachments() throws Exception {
        try (Fixture fixture = new Fixture()) {
            LanNode.Peer sender = peer("bench", "分页 English");
            fixture.contacts(sender);
            fixture.io.submit(() -> {
                android.database.sqlite.SQLiteDatabase db = fixture.store.getWritableDatabase();
                db.beginTransaction();
                try {
                    for (int packet = 1; packet <= 251; packet++) {
                        LanNode.Message message = file(sender.id(), packet, packet + "-0.txt", packet).message;
                        message.outgoing = true;
                        for (int i = 1; i < 20; i++) {
                            message.files.add(new Protocol.Attachment(i, packet + "-" + i + ".txt", 1000, 1));
                        }
                        assertTrue(fixture.store.message(sender, message, false, false));
                    }
                    db.setTransactionSuccessful();
                } finally {
                    db.endTransaction();
                }
            }).get(60, TimeUnit.SECONDS);
            long[] times = new long[3];
            TaskPageQuery.Page first = fixture.service.archive.submit(() -> {
                assertNotSame(Looper.getMainLooper().getThread(), Thread.currentThread());
                try (ChatStore reader = new ChatStore(fixture.service)) {
                    Map<String, String> names = Collections.singletonMap(sender.id(), sender.name);
                    long start = System.nanoTime();
                    TaskPageQuery.Page page = new TaskPageQuery("", "", 0, 0).read(fixture.service, reader,
                            new ArrayList<>(), names, Collections.emptyMap(), false);
                    page.orderedSources = TaskSource.sorted(page.sources, names, Collections.emptyMap());
                    times[0] = System.nanoTime() - start;
                    assertTrue(page.more);
                    assertEquals(50, page.rows.size());
                    TaskPageQuery.Key last = new TaskPageQuery.Key(page.rows.get(49));
                    int count = page.rows.size();
                    for (int index = 1; index <= 100; index++) {
                        start = System.nanoTime();
                        List<ChatStore.FileTask> rows = reader.taskIndex.page(null, last, 50);
                        times[1] = System.nanoTime() - start;
                        count += rows.size();
                        last = new TaskPageQuery.Key(rows.get(rows.size() - 1));
                    }
                    assertEquals(5020, count);
                    assertEquals(1, last.packet);
                    assertEquals(19, last.ordinal);
                    start = System.nanoTime();
                    List<ChatStore.FileTask> results = reader.taskIndex.searchPage(null, null, 50,
                            "251-19.txt", Collections.emptyList());
                    times[2] = System.nanoTime() - start;
                    assertEquals(1, results.size());
                    return page;
                }
            }).get(60, TimeUnit.SECONDS);
            fixture.show();
            TaskAdapter adapter = (TaskAdapter) fixture.adapter();
            assertSame(Looper.getMainLooper().getThread(), Thread.currentThread());
            long start = System.nanoTime();
            adapter.applyPage(first);
            long apply = System.nanoTime() - start;
            assertEquals(50, adapter.getCount());
            assertEquals("251-0.txt", adapter.items.get(0).file.name);
            System.out.printf(Locale.ROOT, "METRIC files=5020 first_ms=%.3f deep_ms=%.3f search_ms=%.3f apply_ms=%.3f%n",
                    times[0] / 1e6, times[1] / 1e6, times[2] / 1e6, apply / 1e6);
        }
    }

    @Test public void pagesKeepTheOldestSearchMatchAndGuestAtThePageBoundary() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer sender = peer("pages", "长历史设备");
            f.contacts(sender);
            LanNode.Message batch = file(sender.id(), 77, "中文 English 0.txt", 1000).message;
            for (int i = 1; i < 55; i++) batch.files.add(new Protocol.Attachment(i, "中文 English " + i + ".txt", 1, 1));
            f.io.submit(() -> f.store.message(sender, batch, false, false)).get(5, TimeUnit.SECONDS);
            String guest = String.join("", Collections.nCopies(64, "a"));
            f.service.getSharedPreferences("guest_received", 0).edit().putString(guest, "访客.txt")
                    .putString("meta:" + guest, "{\"size\":1,\"time\":900}").commit();
            f.show();
            TaskAdapter tasks = (TaskAdapter)f.adapter();
            assertEquals(50, tasks.getCount());
            assertTrue(tasks.next.isEnabled());
            assertFalse(tasks.previous.isEnabled());
            View decor = f.dialog().getWindow().getDecorView();
            measure(decor, 786, 1500);
            assertEquals("上一页", tasks.previous.getContentDescription());
            assertEquals("下一页", tasks.next.getContentDescription());
            assertEquals(dp(f.activity, 48), tasks.previous.getWidth());
            assertEquals(dp(f.activity, 48), tasks.next.getHeight());
            assertTrue(tasks.next.getLeft() - tasks.previous.getRight() >= dp(f.activity, 12));
            preview(decor, "transfer-page-first.png");
            ListView list = (ListView) findDescription(decor, "传输任务列表");
            list.setSelection(12);
            measure(decor, 786, 1500);
            assertTrue(list.getFirstVisiblePosition() > 0);
            list.fling(2200);
            assertTrue(tasks.scrolling);
            assertTrue(tasks.next.performClick());
            f.awaitPages();
            assertEquals("主动翻页不能等下一次滑动才更新列表", 6, tasks.getCount());
            assertFalse(tasks.scrolling);
            assertFalse(tasks.next.isEnabled());
            assertTrue(tasks.previous.isEnabled());
            measure(decor, 786, 1500);
            assertEquals(0, list.getFirstVisiblePosition());
            TextView first = list.getChildAt(0).findViewWithTag("task-name");
            assertEquals("中文 English 50.txt", first.getText().toString());
            preview(decor, "transfer-page-last.png");
            assertEquals(50, tasks.items.get(0).file.id);
            assertNotNull(tasks.items.get(5).guestFile);
            assertTrue(tasks.previous.performClick()); settle(f.service);
            f.search("English 54"); settle(f.service);
            assertEquals(Collections.singletonList("中文 English 54.txt"), fileNames(tasks));
            f.search("没有这种文件"); settle(f.service);
            assertEquals(0, tasks.getCount());
            try {
                I18n.setLanguage(I18n.EN);
                f.search("Web Guest");
                f.awaitPages();
                assertEquals(Collections.singletonList("访客.txt"), fileNames(tasks));
            } finally {
                I18n.setLanguage(I18n.ZH);
            }
            f.search(""); settle(f.service);
            f.pick("guest"); settle(f.service);
            assertEquals(Collections.singletonList("访客.txt"), fileNames(tasks));
        }
        RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0).edit().putBoolean("dark_mode", true).commit();
        try (Fixture f = new Fixture()) {
            f.show();
            TaskAdapter tasks = (TaskAdapter)f.adapter();
            assertEquals(50, tasks.getCount());
            View decor = f.dialog().getWindow().getDecorView();
            measure(decor, 786, 1500);
            preview(decor, "transfer-page-dark.png");
        }
    }

    @Test public void bulkPauseFromLastPageKeepsTasksOutsideTheSource() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer a = peer("paged-a", "A"), b = peer("paged-b", "B");
            f.contacts(a, b);
            LanNode.Message batch = file(a.id(), 31, "zero", 100).message;
            for (int i = 1; i < 55; i++) batch.files.add(new Protocol.Attachment(i, "文件" + i, 1, 1));
            ChatStore.FileTask outside = file(b.id(), 32, "other", 110);
            f.io.submit(() -> {
                f.store.message(a, batch, false, false);
                f.store.message(b, outside.message, false, false);
            }).get(5, TimeUnit.SECONDS);
            ChatStore.FileTask first = new ChatStore.FileTask(a.id(), batch, batch.files.get(0));
            ChatStore.FileTask last = new ChatStore.FileTask(a.id(), batch, batch.files.get(54));
            enqueue(f.service, a, first); enqueue(f.service, a, last); enqueue(f.service, b, outside);
            f.state(first, 10, "排队中", null); f.state(last, 10, "排队中", null); f.state(outside, 10, "排队中", null);
            f.show("peer:" + a.id());
            TaskAdapter tasks = (TaskAdapter)f.adapter();
            assertTrue(tasks.next.performClick()); settle(f.service);
            assertEquals(5, tasks.getCount());
            assertTrue(findButton(f.menu(), "暂停全部接收").performClick()); settle(f.service);
            assertEquals("已暂停", f.service.progress(a.id(), 31, 0, false).state);
            assertEquals("已暂停", f.service.progress(a.id(), 31, 54, false).state);
            assertEquals("排队中", f.service.progress(b.id(), 32, 0, false).state);
        }
    }

    @Test public void clearingSingleMatchThenPausingIncludesOtherPages() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer a = peer("search-a", "A"), b = peer("search-b", "B");
            f.contacts(a, b);
            LanNode.Message batch = file(a.id(), 41, "first.txt", 100).message;
            for (int i = 1; i < 55; i++) batch.files.add(new Protocol.Attachment(i, "资料" + i + ".pdf", 1, 1));
            ChatStore.FileTask outside = file(b.id(), 42, "other.png", 110);
            f.io.submit(() -> {
                f.store.message(a, batch, false, false);
                f.store.message(b, outside.message, false, false);
            }).get(5, TimeUnit.SECONDS);
            for (int id : new int[]{0, 54}) {
                ChatStore.FileTask row = new ChatStore.FileTask(a.id(), batch, batch.files.get(id));
                enqueue(f.service, a, row);
                f.state(row, 10, "排队中", null);
            }
            enqueue(f.service, b, outside);
            f.state(outside, 10, "排队中", null);
            f.show("peer:" + a.id());
            // 固定住批量读取，确保改搜索词发生在点击之后、结果返回之前。
            CountDownLatch release = new CountDownLatch(1);
            Future<Boolean> barrier = f.service.archive.submit(() -> release.await(5, TimeUnit.SECONDS));
            try {
                assertTrue(findButton(f.menu(), "暂停全部接收").performClick());
                f.input().setText("first");
            } finally {
                release.countDown();
            }
            assertTrue(barrier.get(5, TimeUnit.SECONDS));
            settle(f.service);
            f.awaitPages();
            assertEquals("过期的暂停操作不能影响新搜索", "排队中", f.service.progress(a.id(), 41, 0, false).state);
            assertEquals("排队中", f.service.progress(a.id(), 41, 54, false).state);
            assertEquals(Collections.singletonList("first.txt"), fileNames(f.adapter()));
            f.input().setText("");
            assertTrue(findButton(f.menu(), "暂停全部接收").performClick());
            settle(f.service);
            f.awaitPages();
            assertEquals("已暂停", f.service.progress(a.id(), 41, 0, false).state);
            assertEquals("清空搜索后也要暂停第二页", "已暂停", f.service.progress(a.id(), 41, 54, false).state);
            assertEquals("排队中", f.service.progress(b.id(), 42, 0, false).state);
        }
    }

    @Test public void pageTurnDuringBulkPauseStillPausesAllMatchingPages() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer a = peer("turn-a", "A"), b = peer("turn-b", "B");
            f.contacts(a, b);
            LanNode.Message batch = file(a.id(), 51, "first.txt", 100).message;
            for (int i = 1; i < 55; i++) batch.files.add(new Protocol.Attachment(i, "文件" + i + ".pdf", 1, 1));
            ChatStore.FileTask outside = file(b.id(), 52, "other.png", 110);
            f.io.submit(() -> {
                f.store.message(a, batch, false, false);
                f.store.message(b, outside.message, false, false);
            }).get(5, TimeUnit.SECONDS);
            for (int id : new int[]{0, 54}) {
                ChatStore.FileTask row = new ChatStore.FileTask(a.id(), batch, batch.files.get(id));
                enqueue(f.service, a, row);
                f.state(row, 10, "排队中", null);
            }
            enqueue(f.service, b, outside);
            f.state(outside, 10, "排队中", null);
            f.show("peer:" + a.id());
            TaskAdapter tasks = (TaskAdapter) f.adapter();
            CountDownLatch release = new CountDownLatch(1);
            Future<Boolean> barrier = f.service.archive.submit(() -> release.await(5, TimeUnit.SECONDS));
            try {
                assertTrue(findButton(f.menu(), "暂停全部接收").performClick());
                assertTrue(tasks.next.performClick());
            } finally {
                release.countDown();
            }
            assertTrue(barrier.get(5, TimeUnit.SECONDS));
            settle(f.service);
            f.awaitPages();
            assertEquals("翻页不应作废同筛选的批量暂停", "已暂停", f.service.progress(a.id(), 51, 0, false).state);
            assertEquals("翻页后末页排队项也应暂停", "已暂停", f.service.progress(a.id(), 51, 54, false).state);
            assertEquals("排队中", f.service.progress(b.id(), 52, 0, false).state);
            assertEquals(1, tasks.page);
            assertEquals(5, tasks.getCount());

            // 对比：读取期间切换来源仍应作废旧批量请求。
            ChatStore.FileTask first = new ChatStore.FileTask(a.id(), batch, batch.files.get(0));
            enqueue(f.service, a, first);
            f.state(first, 10, "排队中", null);
            View menu = f.menu();
            settle(f.service);
            Button pause = findButton(menu, "暂停全部接收");
            assertNotNull("只有其他页有排队项，也必须能暂停", pause);
            CountDownLatch switchRelease = new CountDownLatch(1);
            Future<Boolean> switchBarrier = f.service.archive.submit(() -> switchRelease.await(5, TimeUnit.SECONDS));
            try {
                assertTrue(pause.performClick());
                f.pick("peer:" + b.id());
            } finally {
                switchRelease.countDown();
            }
            assertTrue(switchBarrier.get(5, TimeUnit.SECONDS));
            settle(f.service);
            f.awaitPages();
            assertEquals("切换来源后旧批量暂停必须作废", "排队中", f.service.progress(a.id(), 51, 0, false).state);
        }
    }

    @Test public void backgroundBeforeSearchDelayAppliesPendingSearchFromFirstPageOnResume() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer a = peer("bg-a", "A");
            f.contacts(a);
            LanNode.Message batch = file(a.id(), 61, "match-first.txt", 100).message;
            for (int i = 1; i < 54; i++) batch.files.add(new Protocol.Attachment(i, "普通" + i + ".txt", 1, 1));
            batch.files.add(new Protocol.Attachment(54, "match-last.txt", 1, 1));
            f.io.submit(() -> f.store.message(a, batch, false, false)).get(5, TimeUnit.SECONDS);
            f.show("peer:" + a.id());
            TaskAdapter tasks = (TaskAdapter) f.adapter();
            assertTrue(tasks.next.performClick());
            settle(f.service);
            f.awaitPages();
            assertEquals(1, tasks.page);
            assertEquals(5, tasks.getCount());

            // 未修改搜索词直接切后台并回到前台时，应保留当前页码。
            f.activityController.pause();
            f.activityController.resume();
            settle(f.service);
            f.awaitPages();
            assertEquals(1, tasks.page);
            assertEquals(5, tasks.getCount());

            // 第 2 页输入搜索词后 120ms 内切后台再回来，应回到第 1 页并包含首页匹配。
            f.input().setText("match");
            f.activityController.pause().stop().start().resume();
            settle(f.service);
            f.awaitPages();
            assertEquals(0, tasks.page);
            assertEquals(Arrays.asList("match-first.txt", "match-last.txt"), fileNames(tasks));
        }
    }

    @Test public void chatMenuAndNoArgumentChooseTheirOwnDefaultAndKeepToggleBehavior()throws Exception {
        try(Fixture f=new Fixture()) {
            LanNode.Peer peer=peer("a","没有文件记录的联系人");f.contacts(peer);
            invoke(f.activity,"open",new Class<?>[]{String.class},peer.id());settle(f.service);
            View transfer=findDescription((View)field(f.activity,"toolbar"),"传输任务");assertNotNull(transfer);assertTrue(transfer.performClick());settle(f.service);
            assertEquals("peer:"+peer.id(),field(f.adapter(),"selectedSource"));assertEquals(Arrays.asList("全部",peer.name),sourceNames(f.sources()));assertEquals(0,f.adapter().getCount());assertEquals(View.VISIBLE,f.input().getVisibility());
            View selected=f.sources().getChildAt(1);assertTrue(selected.isSelected());assertEquals(peer.name+"，已选中",selected.getContentDescription());
            f.pick("");assertEquals(Collections.singletonList("全部"),sourceNames(f.sources()));f.dialog().dismiss();
            f.show();assertEquals("",field(f.adapter(),"selectedSource"));assertEquals(Collections.singletonList("全部"),sourceNames(f.sources()));
            invoke(f.activity,"showTasks",new Class<?>[0]);settle(f.service);assertNull(field(f.activity,"tasksDialog"));assertNull(field(f.activity,"taskAdapter"));
            invoke(f.activity,"open",new Class<?>[]{String.class},"");settle(f.service);
            invoke(f.activity,"showMenu",new Class<?>[]{View.class},field(f.activity,"root"));
            View menu=ShadowDialog.getLatestDialog().getWindow().getDecorView();assertNull(findButton(menu,"传输任务"));assertNull(findButton(menu,"刷新"));ShadowDialog.getLatestDialog().dismiss();
            ViewGroup toolbar=(ViewGroup)field(f.activity,"toolbar");View tasks=findDescription(toolbar,"传输任务");assertNotNull(tasks);
            View guestEntry=findDescription(toolbar,"临时浏览器传输");assertNotNull(guestEntry);
            assertEquals(toolbar.indexOfChild(guestEntry)+1,toolbar.indexOfChild(tasks));assertEquals(toolbar.getChildCount()-2,toolbar.indexOfChild(tasks));assertEquals(Math.round(48*f.activity.getResources().getDisplayMetrics().density),tasks.getLayoutParams().width);
            assertTrue(tasks.performClick());settle(f.service);
            assertEquals("",field(f.adapter(),"selectedSource"));assertEquals(View.VISIBLE,f.input().getVisibility());
        }
    }

    @Test public void pullRefreshOnlyHandlesDownwardGestureAtTopAndKeepsDisconnectedIntent()throws Exception {
        try(Fixture f=new Fixture()) {
            View list=(View)field(f.activity,"list");assertTrue(list.getParent() instanceof PullRefreshLayout);
            PullRefreshLayout pull=(PullRefreshLayout)list.getParent();
            java.util.concurrent.atomic.AtomicInteger refreshes=new java.util.concurrent.atomic.AtomicInteger();
            AtomicBoolean top=new AtomicBoolean(true);pull.setTarget(top::get);pull.setOnRefresh(()->{refreshes.incrementAndGet();return false;});
            pull.layout(0,0,786,1000);
            drag(pull,0,0,3,4,false);assertEquals(0,refreshes.get());
            drag(pull,0,0,400,50,false);assertEquals(0,refreshes.get());
            top.set(false);drag(pull,0,0,0,pull.triggerDistance()*4,false);assertEquals(0,refreshes.get());
            top.set(true);drag(pull,0,0,0,pull.triggerDistance()*4,true);assertEquals(0,refreshes.get());
            drag(pull,0,0,0,pull.triggerDistance()*4,false);assertEquals(1,refreshes.get());
            assertEquals(false,invoke(f.activity,"pullRefresh",new Class<?>[0]));assertFalse(f.service.connectionActive());
            assertTrue(ShadowToast.getTextOfLatestToast().contains("连接"));
            assertNotNull(findButton((View)field(f.activity,"root"),"连接"));
        }
    }
    private static void drag(PullRefreshLayout pull,float x,float y,float dx,float dy,boolean cancel) {
        long start=SystemClock.uptimeMillis();
        int[] actions={MotionEvent.ACTION_DOWN,MotionEvent.ACTION_MOVE,MotionEvent.ACTION_MOVE,cancel?MotionEvent.ACTION_CANCEL:MotionEvent.ACTION_UP};
        float[] fractions={0,.1f,1,1};
        for(int i=0;i<actions.length;i++){MotionEvent event=MotionEvent.obtain(start,start+i*30,actions[i],x+dx*fractions[i],y+dy*fractions[i],0);pull.dispatchTouchEvent(event);event.recycle();}
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
    }

    @Test public void guestPanelChoosesGuestAndGuestActionsHaveNoConversationLink()throws Exception {
        try(Fixture f=new Fixture();GuestTransfer guest=new GuestTransfer(f.service,Collections.emptyList(),true,true);
            LanNode node=new LanNode(31236,true,"task-panel","host","任务面板","",quiet())) {
            setField(node,"networkAvailable",true);setField(f.service,"node",node);setField(f.service,"guestTransfer",guest);
            String id="a".repeat(64);File local=new File(f.service.getFilesDir(),"received/"+id);Files.write(local.toPath(),new byte[]{1,2,3});
            f.service.getSharedPreferences("guest_received",0).edit().putString(id,"访客.txt").putString("meta:"+id,new JSONObject().put("size",3).put("time",1000).toString()).commit();
            invoke(f.activity,"showGuest",new Class<?>[0]);Button received=findButton(ShadowDialog.getLatestDialog().getWindow().getDecorView(),"查看已接收文件");assertNotNull(received);assertTrue(received.performClick());settle(f.service);
            assertEquals("guest",field(f.adapter(),"selectedSource"));assertEquals(Arrays.asList("全部","浏览器访客"),sourceNames(f.sources()));assertEquals(1,f.adapter().getCount());
            ChatStore.FileTask item=(ChatStore.FileTask)f.adapter().getItem(0);assertEquals(local,item.guestFile);
            invoke(f.activity,"taskActions",new Class<?>[]{ChatStore.FileTask.class},item);View menu=ShadowDialog.getLatestDialog().getWindow().getDecorView();assertNull(findButton(menu,"查看所在会话"));assertNotNull(findButton(menu,"打开文件"));ShadowDialog.getLatestDialog().dismiss();
            f.dialog().dismiss();f.show();assertEquals("",field(f.adapter(),"selectedSource"));assertEquals(1,f.adapter().getCount());
        }
    }

    @Test public void sourcesUseAllRecordsStableNewestOrderAndRemovedDevicePlaceholders()throws Exception {
        try(Fixture f=new Fixture()) {
            LanNode.Peer newest=peer("n","最近设备"),alpha=peer("a","Alpha"),zebra=peer("z","Zebra"),empty=peer("e","无记录");alpha.avatar="builtin:3";f.contacts(newest,alpha,zebra,empty);f.show();
            ChatStore.FileTask n=file(newest.id(),1,"n.bin",500),a=file(alpha.id(),2,"a.bin",300),z=file(zebra.id(),3,"z.bin",300),ghostA=file("device:ghost-a",4,"旧设备 A.bin",200),ghostB=file("device:ghost-b",5,"旧设备 B.bin",200),guest=file("browser-guests",6,"访客.bin",400);guest.guestFile=new File(f.service.getFilesDir(),"received/guest-source");
            f.rows(ghostB,z,n,guest,ghostA,a,file(alpha.id(),7,"更旧记录.bin",100));
            assertEquals(Arrays.asList("全部","最近设备","浏览器访客","Alpha","Zebra","已移除的设备","已移除的设备"),sourceNames(f.sources()));
            assertEquals("task-source:peer:device:ghost-a",f.sources().getChildAt(5).getTag());assertEquals("task-source:peer:device:ghost-b",f.sources().getChildAt(6).getTag());
            AvatarDrawable avatar=(AvatarDrawable)((ViewGroup)((ViewGroup)f.sources().getChildAt(3)).getChildAt(0)).getChildAt(0).getBackground();assertEquals("builtin:3",avatar.avatarValue());assertFalse(avatar.isOnline());
            AvatarDrawable placeholder=(AvatarDrawable)((ViewGroup)((ViewGroup)f.sources().getChildAt(5)).getChildAt(0)).getChildAt(0).getBackground();assertNull(placeholder.avatarValue());assertFalse(placeholder.isOnline());
            View stable=f.sources().getChildAt(0);f.search("没有结果");assertEquals(0,f.adapter().getCount());assertSame(stable,f.sources().getChildAt(0));findButton(f.dialog().getWindow().getDecorView(),"已完成").performClick();assertSame(stable,f.sources().getChildAt(0));
            f.dialog().dismiss();f.show("peer:"+empty.id());f.rows(n,a,z,guest,ghostB,ghostA);
            assertEquals("无记录",sourceNames(f.sources()).get(1));assertTrue(f.sources().getChildAt(1).isSelected());assertEquals(0,f.adapter().getCount());
            f.pick("peer:"+alpha.id());assertFalse(sourceNames(f.sources()).contains("无记录"));assertEquals(1,f.adapter().getCount());
        }
    }

    @Test public void unchangedSourcePresentationDoesNotRebuildAndRenameAvatarOrOrderDoes()throws Exception {
        try(Fixture f=new Fixture()) {
            LanNode.Peer a=peer("a","原名称"),b=peer("b","另一设备");a.avatar="builtin:1";f.contacts(a,b);f.show();
            ChatStore.FileTask first=file(a.id(),1,"first.bin",500),second=file(b.id(),2,"second.bin",300);f.rows(first,second);View stable=f.sources().getChildAt(1);
            for(int i=0;i<5;i++)f.activity.transfersChanged();Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));assertSame(stable,f.sources().getChildAt(1));
            first.message.time=600;refresh(f.adapter());assertSame("时间改变但顺序不变时无需重建来源",stable,f.sources().getChildAt(1));
            ChatStore.Conversation contact=f.service.conversations().stream().filter(item->item.peer.id().equals(a.id())).findFirst().orElseThrow();contact.note="当前备注名";contact.peer.avatar="builtin:2";f.activity.transfersChanged();Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
            assertNotSame(stable,f.sources().getChildAt(1));assertEquals("当前备注名",sourceNames(f.sources()).get(1));assertTrue(((TextView)f.taskRow(0).findViewWithTag("task-meta")).getText().toString().contains("当前备注名"));
            AvatarDrawable avatar=(AvatarDrawable)((ViewGroup)((ViewGroup)f.sources().getChildAt(1)).getChildAt(0)).getChildAt(0).getBackground();assertEquals("builtin:2",avatar.avatarValue());
            second.message.time=700;refresh(f.adapter());assertEquals("另一设备",sourceNames(f.sources()).get(1));
        }
    }

    @Test public void sourceStateAndSearchIntersectWithoutHidingSearchOnSourceSwitch()throws Exception {
        try(Fixture f=new Fixture()) {
            LanNode.Peer a=peer("a","设备 Alpha"),b=peer("b","设备 Beta");f.contacts(a,b);f.show();
            ChatStore.FileTask pending=file(a.id(),1,"common-pending.txt",100),active=file(a.id(),2,"common-active.txt",100),saved=file(a.id(),3,"common-saved.txt",100),other=file(b.id(),4,"common-other.txt",100),unmatched=file(a.id(),5,"another.txt",100);saved.message.state="已保存";Files.write(f.service.receivedFile(saved.peer,saved.message.number,saved.file).toPath(),new byte[]{1});f.state(active,25,"接收中",new LanNode.Transfer());
            ChatStore.FileTask rejected = file(a.id(), 6, "common-拒绝.pdf", 100);
            ChatStore.FileTask canceled = file(a.id(), 7, "common-取消.png", 100);
            f.state(rejected, 0, "已拒绝", null);
            f.state(canceled, 0, "对方已取消发送", null);
            f.rows(pending, active, saved, other, unmatched, rejected, canceled);
            f.pick("peer:" + a.id());
            f.search(" COMMON ");
            assertEquals(5, f.adapter().getCount());
            View stableSource = f.sources().getChildAt(0);
            findButton(f.dialog().getWindow().getDecorView(),"进行中").performClick();assertEquals(Collections.singletonList("common-active.txt"),fileNames(f.adapter()));assertSame(stableSource,f.sources().getChildAt(0));
            findButton(f.dialog().getWindow().getDecorView(),"待处理").performClick();assertEquals(Collections.singletonList("common-pending.txt"),fileNames(f.adapter()));
            f.pick("peer:"+b.id());assertEquals(View.VISIBLE,f.input().getVisibility());assertEquals(" COMMON ",f.input().getText().toString());assertEquals(Collections.singletonList("common-other.txt"),fileNames(f.adapter()));
            f.pick("peer:"+a.id());findButton(f.dialog().getWindow().getDecorView(),"已完成").performClick();assertEquals(Collections.singletonList("common-saved.txt"),fileNames(f.adapter()));assertTrue(((TextView)field(f.adapter(),"count")).getText().toString().startsWith("1 个文件 · 1 个已完成"));
            SendPreparationQueue.Preparation prep = new SendPreparationQueue.Preparation(f.service, a, "unrelated.bin", 1);
            f.service.preparations.preparing.add(prep);
            f.activity.transferTasksUi.batchActions.cancelCurrentScope(false);
            assertFalse("已完成筛选不应取消聊天页的准备批次", prep.canceled);
            assertFalse(f.activity.transferTasksUi.batchActions.isBusy());
            findButton(f.dialog().getWindow().getDecorView(), "全部").performClick();
            f.search("common-active");
            f.activity.transferTasksUi.batchActions.cancelCurrentScope(true);
            Dialog confirm = ShadowDialog.getLatestDialog();
            assertNotSame(f.dialog(), confirm);
            f.input().setText("common-saved");
            assertTrue(findButton(confirm.getWindow().getDecorView(), "取消任务").performClick());
            assertFalse(prep.canceled);
            assertFalse(f.service.progress(a.id(), 2, 0, false).task.isCancelled());
            f.pick("");
            f.search("设备 Alpha");
            assertEquals(6, f.adapter().getCount());
            assertFalse(fileNames(f.adapter()).contains("common-other.txt"));
        }
    }

    @Test public void searchStaysVisibleDebouncesAndBackClosesPageWithoutForcedKeyboard()throws Exception {
        try(Fixture f=new Fixture()) {
            f.show();f.rows(file("unknown",1,"needle.txt",100),file("unknown",2,"other.txt",100));
            EditText input=f.input();assertNull(findDescription(f.dialog().getWindow().getDecorView(),"搜索"));assertEquals("搜索文件或设备",input.getHint());assertEquals(View.VISIBLE,input.getVisibility());
            assertFalse(input.hasFocus());assertFalse(Shadows.shadowOf(f.activity.getSystemService(InputMethodManager.class)).isSoftInputVisible());
            Changes changes=new Changes();f.adapter().registerDataSetObserver(changes);
            input.setText("n");input.setText("ne");input.setText("needle");assertEquals(0,changes.count);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150));assertEquals(1,changes.count);assertEquals(1,f.adapter().getCount());
            f.search("无匹配");assertEquals("没有匹配的文件或设备",((TextView)field(f.adapter(),"empty")).getText());
            f.search("");findButton(f.dialog().getWindow().getDecorView(),"已完成").performClick();assertEquals("当前筛选下没有传输任务",((TextView)field(f.adapter(),"empty")).getText());
            input.setText("needle");BaseAdapter adapter=f.adapter();f.activity.onBackPressed();Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));assertNull(field(f.activity,"tasksDialog"));assertNull(field(f.activity,"taskAdapter"));assertFalse(f.activity.isFinishing());assertFalse(((android.os.Handler)field(adapter,"clockHandler")).hasCallbacks((Runnable)field(adapter,"deferredRefresh")));
        }
    }

    @Test public void taskTimeUsesLocalPadded24HourFormatsAndOmitsMissingOrInvalidValues()throws Exception {
        TimeZone previous=TimeZone.getDefault();TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
        try {
            long now=time("2026-11-25 14:00");assertEquals("08:05",taskTime(time("2026-11-25 08:05"),now));assertEquals("02-03 08:05",taskTime(time("2026-02-03 08:05"),now));assertEquals("2025-02-03 08:05",taskTime(time("2025-02-03 08:05"),now));
            assertEquals("",taskTime(0,now));assertEquals("",taskTime(-1,now));assertEquals("",taskTime(Long.MAX_VALUE,now));assertEquals("11-25 08:05",taskTime(time("2026-11-25 08:05"),time("2026-11-26 00:00")));assertEquals("2026-11-25 08:05",taskTime(time("2026-11-25 08:05"),time("2027-01-01 00:00")));
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"));assertEquals("00:05",taskTime(time("2026-11-25 00:05"),time("2026-11-25 14:00")));
        }finally{TimeZone.setDefault(previous);}
    }

    @Test public void rowTimeParticipatesInSignatureAndMidnightRefreshWithoutSourceRebuild()throws Exception {
        TimeZone previous=TimeZone.getDefault();TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
        try {
            AtomicLong now=new AtomicLong(time("2026-11-25 23:59"));
            try(Fixture f=new Fixture()) {
                f.show();setField(f.adapter(),"clock",(java.util.function.LongSupplier)now::get);invoke(f.adapter(),"scheduleDayRefresh",new Class<?>[0]);ChatStore.FileTask item=file("unknown",1,"文件.txt",time("2026-11-25 08:05"));f.rows(item);View source=f.sources().getChildAt(1);Changes changes=new Changes();f.adapter().registerDataSetObserver(changes);
                assertEquals("来自 已移除的设备 · 1 B · 08:05",((TextView)f.taskRow(0).findViewWithTag("task-meta")).getText().toString());for(int i=0;i<5;i++)refresh(f.adapter());assertEquals(0,changes.count);assertSame(source,f.sources().getChildAt(1));
                item.message.time+=1000;refresh(f.adapter());assertEquals("秒变化未改变展示时间时不刷新",0,changes.count);assertSame(source,f.sources().getChildAt(1));
                now.set(time("2026-11-26 00:00"));Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(1));assertEquals(1,changes.count);assertSame(source,f.sources().getChildAt(1));assertEquals("来自 已移除的设备 · 1 B · 11-25 08:05",((TextView)f.taskRow(0).findViewWithTag("task-meta")).getText().toString());
                item.message.outgoing=true;item.message.time=0;refresh(f.adapter());assertEquals("发送给 已移除的设备 · 1 B",((TextView)f.taskRow(0).findViewWithTag("task-meta")).getText().toString());item.message.time=-1;refresh(f.adapter());int unchanged=changes.count;item.message.time=Long.MAX_VALUE;refresh(f.adapter());assertEquals(unchanged,changes.count);assertFalse(((TextView)f.taskRow(0).findViewWithTag("task-meta")).getText().toString().contains("1970"));
                BaseAdapter adapter=f.adapter();android.os.Handler clock=(android.os.Handler)field(adapter,"clockHandler");Runnable callback=(Runnable)field(adapter,"dayRefresh");assertTrue(clock.hasCallbacks(callback));f.dialog().dismiss();Shadows.shadowOf(Looper.getMainLooper()).idle();assertNull(field(f.activity,"tasksDialog"));assertFalse(clock.hasCallbacks(callback));now.set(time("2026-11-28 00:00"));Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofDays(2));assertEquals(unchanged,changes.count);
            }
        }finally{TimeZone.setDefault(previous);}
    }

    @Test public void continueFromHeaderAndRowUsesDisplayedIntersectionAndLeavesOutsideActiveQueue()throws Exception {
        try(Fixture f=new Fixture()) {
            LanNode.Peer a=peer("a","设备 A"),b=peer("b","设备 B");f.contacts(a,b);f.show();
            ChatStore.FileTask inside=file(a.id(),1,"match-pending.txt",100),hiddenSearch=file(a.id(),2,"hidden.txt",100),hiddenState=file(a.id(),3,"match-saved.txt",100),outsideQueue=file(b.id(),4,"match-outside.txt",100),outsideActive=file(b.id(),5,"active.txt",100);
            f.io.submit(() -> f.store.message(a, inside.message, false, true)).get(5, TimeUnit.SECONDS);
            Files.write(f.service.receivedFile(hiddenState.peer,hiddenState.message.number,hiddenState.file).toPath(),new byte[]{1});hiddenState.message.state="已保存";
            LanNode.Transfer active=new LanNode.Transfer();setActive(f.service,b,outsideActive,active);Object queued=enqueue(f.service,b,outsideQueue);f.state(outsideQueue,10,"排队中",null);f.state(inside,20,"已暂停",null);f.state(hiddenSearch,20,"已暂停",null);
            f.rows(inside,hiddenSearch,hiddenState,outsideQueue,outsideActive);f.pick("peer:"+a.id());f.search("match");findButton(f.dialog().getWindow().getDecorView(),"待处理").performClick();assertEquals(Collections.singletonList("match-pending.txt"),fileNames(f.adapter()));
            Button resume = findButton(f.menu(), "继续全部接收");
            assertNotNull(resume);
            assertTrue(resume.performClick());
            settle(f.service);
            assertEquals("排队中",f.service.progress(inside.peer,inside.message.number,inside.file.id,false).state);assertEquals("已暂停",f.service.progress(hiddenSearch.peer,hiddenSearch.message.number,hiddenSearch.file.id,false).state);assertNull(f.service.progress(hiddenState.peer,hiddenState.message.number,hiddenState.file.id,false));assertSame(queued,waiting(f.service).get(f.service.receivedFile(outsideQueue.peer,outsideQueue.message.number,outsideQueue.file).getName()));assertFalse(active.isPaused());assertEquals("接收中",f.service.progress(outsideActive.peer,outsideActive.message.number,outsideActive.file.id,false).state);
            waiting(f.service).remove(f.service.receivedFile(inside.peer,inside.message.number,inside.file).getName());f.state(inside,20,"已暂停",null);refresh(f.adapter());invoke(f.activity,"taskActions",new Class<?>[]{ChatStore.FileTask.class},inside);
            UiTest.awaitFileQuery(f.activity);
            resume=findButton(ShadowDialog.getLatestDialog().getWindow().getDecorView(),"继续当前列表中的接收");assertNotNull(resume);assertTrue(resume.performClick());
            settle(f.service);
            assertEquals("排队中",f.service.progress(inside.peer,inside.message.number,inside.file.id,false).state);assertEquals("已暂停",f.service.progress(hiddenSearch.peer,hiddenSearch.message.number,hiddenSearch.file.id,false).state);assertSame(queued,waiting(f.service).get(f.service.receivedFile(outsideQueue.peer,outsideQueue.message.number,outsideQueue.file).getName()));assertFalse(active.isPaused());
        }
    }

    @Test public void pauseOnlyDisplayedQueueThenActiveAndPreservesOutsideTasks()throws Exception {
        try(Fixture f=new Fixture()) {
            LanNode.Peer a=peer("a","设备 A"),b=peer("b","设备 B");f.contacts(a,b);f.show();
            ChatStore.FileTask activeItem=file(a.id(),1,"match-active.txt",100),insideQueue=file(a.id(),2,"match-queued.txt",100),hiddenSearch=file(a.id(),3,"hidden-queued.txt",100),outsideQueue=file(b.id(),4,"match-outside.txt",100),hiddenState=file(a.id(),5,"match-not-running.txt",100);
            LanNode.Transfer active=new LanNode.Transfer();setActive(f.service,a,activeItem,active);enqueue(f.service,a,insideQueue);Object hidden=enqueue(f.service,a,hiddenSearch),outside=enqueue(f.service,b,outsideQueue);
            f.state(insideQueue,10,"排队中",null);f.state(hiddenSearch,10,"排队中",null);f.state(outsideQueue,10,"排队中",null);
            f.rows(activeItem,insideQueue,hiddenSearch,outsideQueue,hiddenState);f.pick("peer:"+a.id());f.search("match");findButton(f.dialog().getWindow().getDecorView(),"进行中").performClick();assertEquals(Arrays.asList("match-active.txt","match-queued.txt"),fileNames(f.adapter()));
            Button pause = findButton(f.menu(), "暂停全部接收");
            assertNotNull(pause);
            assertTrue(pause.performClick());
            settle(f.service);
            assertTrue(active.isPaused());assertEquals("已暂停",f.service.progress(insideQueue.peer,insideQueue.message.number,insideQueue.file.id,false).state);assertFalse(waiting(f.service).containsKey(f.service.receivedFile(insideQueue.peer,insideQueue.message.number,insideQueue.file).getName()));assertSame(hidden,waiting(f.service).get(f.service.receivedFile(hiddenSearch.peer,hiddenSearch.message.number,hiddenSearch.file).getName()));assertSame(outside,waiting(f.service).get(f.service.receivedFile(outsideQueue.peer,outsideQueue.message.number,outsideQueue.file).getName()));assertEquals("排队中",f.service.progress(outsideQueue.peer,outsideQueue.message.number,outsideQueue.file.id,false).state);assertNull(f.service.progress(hiddenState.peer,hiddenState.message.number,hiddenState.file.id,false));
            LanNode.Transfer outsideActive=new LanNode.Transfer();setActive(f.service,b,outsideQueue,outsideActive);enqueue(f.service,a,insideQueue);f.state(insideQueue,10,"排队中",null);f.rows(insideQueue,outsideQueue);f.search("match");refresh(f.adapter());assertEquals(Collections.singletonList("match-queued.txt"),fileNames(f.adapter()));
            pause = findButton(f.menu(), "暂停全部接收");
            assertTrue(pause.performClick());
            settle(f.service);
            assertFalse("列表外活跃任务不能暂停",outsideActive.isPaused());assertEquals("接收中",f.service.progress(outsideQueue.peer,outsideQueue.message.number,outsideQueue.file.id,false).state);assertEquals("已暂停",f.service.progress(insideQueue.peer,insideQueue.message.number,insideQueue.file.id,false).state);
        }
    }

    @Test public void selectedSourceConversationActionLocatesHistoricalMessageAndKeepsMissingConversationOpen()throws Exception {
        try(Fixture f=new Fixture()) {
            LanNode.Peer a=peer("a","文件会话"),b=peer("b","当前会话");f.contacts(a,b);ChatStore.FileTask target=file(a.id(),1,"历史文件.txt",1000);
            f.io.submit(()->{f.store.message(a,target.message,false,false);for(int i=2;i<205;i++){LanNode.Message message=new LanNode.Message();message.number=i;message.time=1000+i;message.text="后来的普通消息 "+i;message.state="已收到";f.store.message(a,message,false,false);}}).get(5,TimeUnit.SECONDS);
            invoke(f.activity,"open",new Class<?>[]{String.class},b.id());settle(f.service);f.show("peer:"+a.id());assertEquals(1,f.adapter().getCount());
            invoke(f.activity,"taskActions",new Class<?>[]{ChatStore.FileTask.class},f.adapter().getItem(0));Button locate=findButton(ShadowDialog.getLatestDialog().getWindow().getDecorView(),"查看所在会话");assertNotNull(locate);assertTrue(locate.performClick());settle(f.service);
            assertNull(field(f.activity,"tasksDialog"));assertNull(field(f.activity,"taskAdapter"));assertEquals(a.id(),field(f.activity,"selected"));View root=(View)field(f.activity,"root");measure(root,786,1500);((ScrollView)field(f.activity,"scroll")).getViewTreeObserver().dispatchOnPreDraw();assertEquals("1:false",field(f.activity,"locatedMessage"));
            f.io.submit(()->f.store.deleteMessages(a.id(),Collections.singletonList(target.message))).get(5,TimeUnit.SECONDS);f.show("peer:"+a.id());f.rows(target);
            invoke(f.activity,"taskActions",new Class<?>[]{ChatStore.FileTask.class},target);findButton(ShadowDialog.getLatestDialog().getWindow().getDecorView(),"查看所在会话").performClick();settle(f.service);measure((View)field(f.activity,"root"),786,1500);((ScrollView)field(f.activity,"scroll")).getViewTreeObserver().dispatchOnPreDraw();
            assertEquals(a.id(),field(f.activity,"selected"));assertNull(field(f.activity,"tasksDialog"));assertEquals("这条消息已删除",ShadowToast.getTextOfLatestToast());assertFalse(f.activity.isFinishing());
        }
    }

    @Test public void sourceSelectionAndSearchRenderLightDarkAndOverflowIsScrollable()throws Exception {
        long now=time("2026-11-25 14:20");
        for(boolean dark:new boolean[]{false,true}) {
            RuntimeEnvironment.getApplication().getSharedPreferences("settings",0).edit().putBoolean("dark_mode",dark).commit();
            try(Fixture f=new Fixture()) {
                LanNode.Peer[] contacts=new LanNode.Peer[10];List<ChatStore.FileTask> rows=new ArrayList<>();
                for(int i=0;i<contacts.length;i++){contacts[i]=peer("preview-"+i,i==1?"中文 English 很长联系人名称":"联系人 "+i);contacts[i].avatar="builtin:"+i;for(int j=0;j<(i==1?8:1);j++)rows.add(file(contacts[i].id(),i*10+j+1,j==0?"中文与 English 很长文件名-Project-delivery-2026.zip":"项目资料 "+j+".pdf",now-i*60000));}
                contacts[0].avatar=customAvatar();f.contacts(contacts);f.show("peer:"+contacts[1].id());setField(f.adapter(),"clock",(java.util.function.LongSupplier)()->now);f.rows(rows.toArray(new ChatStore.FileTask[0]));View decor=f.dialog().getWindow().getDecorView();measure(decor,786,1500);Shadows.shadowOf(Looper.getMainLooper()).idle();measure(decor,786,1500);
                int accent=(Integer)field(f.activity,"BLUE");View selected=f.sources().findViewWithTag("task-source:peer:"+contacts[1].id());assertTrue(selected.isSelected());assertEquals(accent,((TextView)((ViewGroup)selected).getChildAt(1)).getCurrentTextColor());assertEquals(dp(f.activity,120),selected.getWidth());assertEquals(dp(f.activity,68),f.sources().findViewWithTag("task-source:").getWidth());View circle=((ViewGroup)selected).getChildAt(0);assertEquals(dp(f.activity,44),circle.getWidth());assertEquals(dp(f.activity,40),((ViewGroup)circle).getChildAt(0).getWidth());
                assertNull(findDescription(decor,"向右滚动来源"));assertNull(findDescription(decor,"向左滚动来源"));HorizontalScrollView scroller=(HorizontalScrollView)field(f.adapter(),"sourceScroll");View sourceBar=(View)field(f.adapter(),"sourceBar");assertEquals(sourceBar.getWidth()-sourceBar.getPaddingLeft()-sourceBar.getPaddingRight(),scroller.getWidth());assertTrue(f.sources().getWidth()>scroller.getWidth());preview(decor,"transfers-sources-"+(dark?"dark":"light")+".png");
                f.search("项目");Shadows.shadowOf(Looper.getMainLooper()).idle();measure(decor,786,1500);assertTrue(f.input().hasFocus());assertEquals(View.VISIBLE,f.input().getVisibility());assertEquals(7,f.adapter().getCount());preview(decor,"transfers-sources-search-"+(dark?"dark":"light")+".png");
                f.pick("peer:"+contacts[9].id());Shadows.shadowOf(Looper.getMainLooper()).idle();measure(decor,786,1500);selected=f.sources().findViewWithTag("task-source:peer:"+contacts[9].id());assertTrue(scroller.getScrollX()>0);assertTrue(selected.getLeft()>=scroller.getScrollX());assertTrue(selected.getRight()<=scroller.getScrollX()+scroller.getWidth());assertEquals(View.VISIBLE,f.input().getVisibility());assertEquals(0,f.adapter().getCount());preview(decor,"transfers-sources-scrolled-"+(dark?"dark":"light")+".png");
                int before=scroller.getScrollX();
                long downTime=SystemClock.uptimeMillis();float y=scroller.getHeight()/2f;
                MotionEvent down=MotionEvent.obtain(downTime,downTime,MotionEvent.ACTION_DOWN,dp(f.activity,60),y,0);
                MotionEvent startDrag=MotionEvent.obtain(downTime,downTime+50,MotionEvent.ACTION_MOVE,dp(f.activity,120),y,0);
                MotionEvent move=MotionEvent.obtain(downTime,downTime+100,MotionEvent.ACTION_MOVE,dp(f.activity,250),y,0);
                MotionEvent up=MotionEvent.obtain(downTime,downTime+200,MotionEvent.ACTION_UP,dp(f.activity,250),y,0);
                try {
                    assertTrue(scroller.dispatchTouchEvent(down));
                    assertTrue(scroller.dispatchTouchEvent(startDrag));
                    assertTrue(scroller.dispatchTouchEvent(move));
                    assertTrue(scroller.dispatchTouchEvent(up));
                    assertTrue("直接横滑应改变来源位置",scroller.getScrollX()<before);
                } finally {down.recycle();startDrag.recycle();move.recycle();up.recycle();}
            }
        }
    }

    @Test @Config(qualifiers="w640dp-h360dp-xhdpi") public void landscapeLargeFontAndImeInsetsLeaveScrollableListVisible()throws Exception {
        RuntimeEnvironment.setFontScale(1.8f);long now=time("2026-11-25 14:20");
        try(Fixture f=new Fixture()) {
            LanNode.Peer peer=peer("large","很长的联系人名称 Long device name");f.contacts(peer);f.show("peer:"+peer.id());setField(f.adapter(),"clock",(java.util.function.LongSupplier)()->now);ChatStore.FileTask[] rows=new ChatStore.FileTask[15];for(int i=0;i<rows.length;i++)rows[i]=file(peer.id(),i,"中文 English 项目文件 "+i+".txt",now);f.rows(rows);f.search("项目");
            View decor=f.dialog().getWindow().getDecorView();measure(decor,1280,720);ListView list=(ListView)findDescription(decor,"传输任务列表");assertTrue("横屏大字号列表没有可见高度",list.getHeight()>=dp(f.activity,80));assertEquals(15,f.adapter().getCount());assertTrue(list.canScrollVertically(1));
            LinearLayout page=(LinearLayout)((ViewGroup)f.input().getParent()).getParent().getParent();WindowInsets insets=new WindowInsets.Builder().setInsets(WindowInsets.Type.systemBars(),Insets.of(0,dp(f.activity,24),0,dp(f.activity,24))).setInsets(WindowInsets.Type.ime(),Insets.of(0,0,0,dp(f.activity,100))).build();page.dispatchApplyWindowInsets(insets);measure(decor,1280,720);
            assertEquals(dp(f.activity,100),page.getPaddingBottom());assertTrue("输入法 inset 后列表应保留空间",list.getHeight()>dp(f.activity,44));assertTrue(list.canScrollVertically(1));assertEquals(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,f.dialog().getWindow().getAttributes().softInputMode&WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST);
            ScrollView controls=(ScrollView)f.input().getParent().getParent();assertTrue("高度不足时顶部筛选区应可滚动",controls.canScrollVertically(1));preview(decor,"transfers-sources-landscape-large-font-ime.png");
        }finally{RuntimeEnvironment.setFontScale(1f);}
    }

    private static final class Changes extends android.database.DataSetObserver {int count;@Override public void onChanged(){count++;}}
    static LanNode.Peer peer(String id, String name) throws Exception {
        LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:31234"), id, "test", name, "");
        peer.conversationId = "device:" + id;
        return peer;
    }
    static ChatStore.FileTask file(String peer, long packet, String name, long time) {
        LanNode.Message message = new LanNode.Message();
        message.number = packet;
        message.time = time;
        message.text = "[文件] " + name;
        message.state = "已收到";
        Protocol.Attachment file = new Protocol.Attachment(0, name, 1, 1);
        message.files.add(file);
        return new ChatStore.FileTask(peer, message, file);
    }
    @SuppressWarnings("unchecked") private static Map<String,ChatService.FileProgress> progress(ChatService service)throws Exception {return (Map<String,ChatService.FileProgress>)field(service,"fileProgress");}
    @SuppressWarnings("unchecked") private static Map<String,Object> waiting(ChatService service)throws Exception {return (Map<String,Object>)field(service,"waiting");}
    private static Object request(LanNode.Peer peer,ChatStore.FileTask item)throws Exception {Class<?> type=Class.forName(ChatService.class.getName()+"$ReceiveRequest");Constructor<?> constructor=type.getDeclaredConstructor(LanNode.Peer.class,long.class,Protocol.Attachment.class);constructor.setAccessible(true);return constructor.newInstance(peer,item.message.number,item.file);}
    private static Object enqueue(ChatService service,LanNode.Peer peer,ChatStore.FileTask item)throws Exception {Object request=request(peer,item);waiting(service).put(service.receivedFile(item.peer,item.message.number,item.file).getName(),request);return request;}
    private static void setActive(ChatService service,LanNode.Peer peer,ChatStore.FileTask item,LanNode.Transfer task)throws Exception {
        ChatService.ReceiveRequest request=(ChatService.ReceiveRequest)request(peer,item);request.task=task;
        String key=ChatService.fileKey(item.peer,item.message.number,item.file.id,false);service.activeReceives.put(key,request);
        progress(service).put(key,new ChatService.FileProgress(25,"接收中",task));
    }
    private static LanNode.Listener quiet(){return new LanNode.Listener(){public void peersChanged(){}public void error(String text){}public void message(LanNode.Peer peer,LanNode.Message message,boolean update){}};}
    private static Object field(Object target,String name)throws Exception {Field field=target.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(target);}
    static void setField(Object target,String name,Object value)throws Exception {Field field=target.getClass().getDeclaredField(name);field.setAccessible(true);field.set(target,value);}
    private static Object invoke(Object target,String name,Class<?>[] types,Object... arguments)throws Exception {Method method=target.getClass().getDeclaredMethod(name,types);method.setAccessible(true);Object result=method.invoke(target,arguments);if(target instanceof MainActivity&&name.equals("taskActions"))UiTest.awaitFileQuery((MainActivity)target);return result;}
    private static void refresh(BaseAdapter adapter)throws Exception {invoke(adapter,"refresh",new Class<?>[0]);}
    private static void settle(ChatService service)throws Exception {ExecutorService io=(ExecutorService)field(service,"io");for(int i=0;i<3;i++){io.submit(()->{}).get(5,TimeUnit.SECONDS);service.archive.submit(()->{}).get(5,TimeUnit.SECONDS);Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));}}
    static long time(String text)throws Exception {return new SimpleDateFormat("yyyy-MM-dd HH:mm",Locale.CHINA).parse(text).getTime();}
    private static String taskTime(long time,long now)throws Exception {return (String)invokeStatic("taskTime",new Class<?>[]{long.class,long.class},time,now);}
    private static Object invokeStatic(String name,Class<?>[] types,Object... arguments)throws Exception {Method method=MainActivity.class.getDeclaredMethod(name,types);method.setAccessible(true);return method.invoke(null,arguments);}
    static List<String> sourceNames(LinearLayout sources){List<String> names=new ArrayList<>();for(int i=0;i<sources.getChildCount();i++)names.add(((TextView)((ViewGroup)sources.getChildAt(i)).getChildAt(1)).getText().toString());return names;}
    static List<String> fileNames(BaseAdapter adapter){List<String> names=new ArrayList<>();for(int i=0;i<adapter.getCount();i++)names.add(((ChatStore.FileTask)adapter.getItem(i)).file.name);return names;}
    private static View findDescription(View view,String description){if(description.contentEquals(view.getContentDescription()==null?"":view.getContentDescription()))return view;if(view instanceof ViewGroup)for(int i=0;i<((ViewGroup)view).getChildCount();i++){View found=findDescription(((ViewGroup)view).getChildAt(i),description);if(found!=null)return found;}return null;}
    private static Button findButton(View view,String label){if(view instanceof Button&&label.contentEquals(((Button)view).getText()))return (Button)view;if(view instanceof ViewGroup)for(int i=0;i<((ViewGroup)view).getChildCount();i++){Button found=findButton(((ViewGroup)view).getChildAt(i),label);if(found!=null)return found;}return null;}
    private static int dp(MainActivity activity,float value){return Math.round(value*activity.getResources().getDisplayMetrics().density);}
    private static void measure(View view,int width,int height){view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY));view.layout(0,0,width,height);}
    private static String customAvatar()throws Exception {Bitmap image=Bitmap.createBitmap(128,128,Bitmap.Config.ARGB_8888);image.eraseColor(Color.rgb(228,124,60));try(ByteArrayOutputStream output=new ByteArrayOutputStream()){assertTrue(image.compress(Bitmap.CompressFormat.JPEG,85,output));return "image:"+Base64.getEncoder().encodeToString(output.toByteArray());}finally{image.recycle();}}
    private static void preview(View view,String name)throws Exception {File output=new File(System.getProperty("feiq.previewDir"));assertTrue(output.isDirectory()||output.mkdirs());Bitmap bitmap=Bitmap.createBitmap(view.getWidth(),view.getHeight(),Bitmap.Config.ARGB_8888);try{view.draw(new Canvas(bitmap));try(OutputStream stream=new FileOutputStream(new File(output,name))){assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,stream));}}finally{bitmap.recycle();}}
}
