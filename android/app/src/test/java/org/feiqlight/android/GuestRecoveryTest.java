package org.feiqlight.android;

import android.app.Dialog;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.feiqlight.android.core.*;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;
import static org.junit.Assert.*;

/** 覆盖临时分享 G02-G06、A01-A04、U01 的待恢复管理、直达详情、授权回收与端口/队列竞态回归。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w360dp-h750dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class GuestRecoveryTest {
    @After public void resetHooks() {
        GuestLink.indexOverride = null;
    }

    static LanNode.Listener quietListener() {
        return new LanNode.Listener() {
            public void peersChanged() { }
            public void error(String message) { }
            public void message(LanNode.Peer peer, LanNode.Message message, boolean update) { }
        };
    }

    private static List<View> views(View parent) {
        List<View> result = new ArrayList<>();
        if (parent == null) return result;
        result.add(parent);
        if (parent instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) parent;
            for (int i = 0; i < group.getChildCount(); i++) result.addAll(views(group.getChildAt(i)));
        }
        return result;
    }

    static Button findButton(Dialog dialog, String text) {
        for (View v : views(dialog.getWindow().getDecorView())) {
            if (v instanceof Button && v.getVisibility() == View.VISIBLE && text.contentEquals(((Button) v).getText())) {
                return (Button) v;
            }
        }
        return null;
    }

    static boolean hasText(Dialog dialog, String snippet) {
        for (View v : views(dialog.getWindow().getDecorView())) {
            if (v instanceof TextView && v.getVisibility() == View.VISIBLE) {
                CharSequence t = ((TextView) v).getText();
                if (t != null && t.toString().contains(snippet)) return true;
            }
        }
        return false;
    }

    static void settleShares(ChatService service) throws Exception {
        for (int i = 0; i < 4; i++) {
            if (!service.guestCleanup.isShutdown()) service.guestCleanup.submit(() -> { }).get(5, TimeUnit.SECONDS);
            if (!service.guestTasks.isShutdown()) service.guestTasks.submit(() -> { }).get(5, TimeUnit.SECONDS);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }
    }

    static String httpGetGuest(GuestTransfer server) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + server.port() + "/api/guest")
                .openConnection(java.net.Proxy.NO_PROXY);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        conn.setRequestProperty("X-FQ-Guest", server.token);
        try {
            assertEquals(200, conn.getResponseCode());
            try (InputStream in = conn.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static byte[] httpDownloadFirstFile(GuestTransfer server) throws Exception {
        JSONObject json = new JSONObject(httpGetGuest(server));
        String fileId = json.getJSONArray("files").getJSONObject(0).getString("id");
        HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + server.port() + "/file?id=" + fileId)
                .openConnection(java.net.Proxy.NO_PROXY);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        conn.setRequestProperty("X-FQ-Guest", server.token);
        try {
            assertEquals(200, conn.getResponseCode());
            try (InputStream in = conn.getInputStream()) {
                return in.readAllBytes();
            }
        } finally {
            conn.disconnect();
        }
    }

    static void screenshot(Dialog dialog, String name) throws Exception {
        String dirPath = System.getProperty("feiq.previewDir");
        if (dirPath == null || dirPath.isEmpty()) return;
        View view = dialog.getWindow().getDecorView();
        int width = 720, height = 1400;
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.AT_MOST));
        view.layout(0, 0, width, view.getMeasuredHeight());
        Bitmap bitmap = Bitmap.createBitmap(width, Math.max(1, view.getHeight()), Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(bitmap));
        File dir = new File(dirPath);
        assertTrue(dir.isDirectory() || dir.mkdirs());
        try (OutputStream out = new FileOutputStream(new File(dir, name + ".png"))) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
        }
        bitmap.recycle();
    }

    private static SharedPreferences failingCommitPrefs(SharedPreferences real, boolean[] shouldFail) {
        return new SharedPreferences() {
            public Map<String, ?> getAll() { return real.getAll(); }
            public String getString(String k, String d) { return real.getString(k, d); }
            public Set<String> getStringSet(String k, Set<String> d) { return real.getStringSet(k, d); }
            public int getInt(String k, int d) { return real.getInt(k, d); }
            public long getLong(String k, long d) { return real.getLong(k, d); }
            public float getFloat(String k, float d) { return real.getFloat(k, d); }
            public boolean getBoolean(String k, boolean d) { return real.getBoolean(k, d); }
            public boolean contains(String k) { return real.contains(k); }
            public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
            public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
            public Editor edit() {
                Editor inner = real.edit();
                return new Editor() {
                    private boolean removing;
                    public Editor putString(String k, String v) { inner.putString(k, v); return this; }
                    public Editor putStringSet(String k, Set<String> v) { inner.putStringSet(k, v); return this; }
                    public Editor putInt(String k, int v) { inner.putInt(k, v); return this; }
                    public Editor putLong(String k, long v) { inner.putLong(k, v); return this; }
                    public Editor putFloat(String k, float v) { inner.putFloat(k, v); return this; }
                    public Editor putBoolean(String k, boolean v) { inner.putBoolean(k, v); return this; }
                    public Editor remove(String k) { removing = true; inner.remove(k); return this; }
                    public Editor clear() { inner.clear(); return this; }
                    public void apply() { inner.apply(); }
                    public boolean commit() {
                        boolean ok = inner.commit();
                        return !(shouldFail[0] && removing) && ok;
                    }
                };
            }
        };
    }

    /** A01: 开启第一条和第二条直达各自详情、复制/二维码/文本一致、手动重进列表、过时回调不弹旧详情、失败可重试。 */
    @Test public void a01StartOpensDetailDirectlyAndGuardsStaleCallback() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = app.getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        service.networkFactory = manager -> new LanNetwork(manager, Collections::emptyList);
        service.guestFactory = (items, paths, upload, route, text) ->
                new GuestTransfer(service, items, paths, upload, true, null, text);
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(app, ChatService.class), service.onBind(new Intent()));
        try (LanNode node = new LanNode(TestPorts.chat(), true, "a01", "host", "测试", "", quietListener());
             ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
            node.start();
            service.node = node;
            MainActivity activity = ac.get();
            GuestTransfer.saveConfig(app, "2", GuestTransfer.UNIT_HOURS, true, true);

            // 1. 新建第一条 -> 直接进入第一条详情
            activity.guestSharingUi.showGuest();
            Dialog config1 = ShadowDialog.getLatestDialog();
            assertNotNull(findButton(config1, "开启临时传输"));
            findButton(config1, "开启临时传输").performClick();
            settleShares(service);
            Dialog detail1 = ShadowDialog.getLatestDialog();
            assertNotSame(config1, detail1);
            assertNotNull("开启第一条后应直达详情", findButton(detail1, "结束临时传输"));
            assertNotNull("开启文本互传后详情应显示文本入口", findButton(detail1, "文本互传"));
            GuestTransfer first = service.guestHost.sessions.active().get(0);
            findButton(detail1, "复制链接").performClick();
            ClipboardManager cb = app.getSystemService(ClipboardManager.class);
            assertEquals(first.url("127.0.0.1"), cb.getPrimaryClip().getItemAt(0).getText().toString());
            findButton(detail1, "二维码").performClick();
            Intent qrIntent = Shadows.shadowOf(activity).getNextStartedActivity();
            assertNotNull(qrIntent);
            assertEquals(first.url("127.0.0.1") + "&qr", qrIntent.getDataString());
            detail1.dismiss();

            // 2. 手动重进 -> 可见开放列表；从列表新建第二条（关闭文本）-> 直达第二条详情
            activity.guestSharingUi.showGuest();
            Dialog listDialog = ShadowDialog.getLatestDialog();
            assertTrue("手动重进应显示分享列表", hasText(listDialog, "分享列表 · 1"));
            findButton(listDialog, "新建分享").performClick();
            Dialog config2 = ShadowDialog.getLatestDialog();
            Switch textSwitch = (Switch) views(config2.getWindow().getDecorView()).stream()
                    .filter(v -> v instanceof Switch && "文本互传".contentEquals(((Switch) v).getText()))
                    .findFirst().orElseThrow();
            textSwitch.setChecked(false);
            findButton(config2, "开启临时传输").performClick();
            settleShares(service);
            Dialog detail2 = ShadowDialog.getLatestDialog();
            assertNotNull("新建第二条应直达第二条详情", findButton(detail2, "结束临时传输"));
            assertNull("关闭文本互传的第二条不应显示文本入口", findButton(detail2, "文本互传"));
            GuestTransfer second = service.guestHost.sessions.active().get(0);
            assertNotSame(first, second);
            findButton(detail2, "复制链接").performClick();
            assertEquals(second.url("127.0.0.1"), cb.getPrimaryClip().getItemAt(0).getText().toString());
            detail2.dismiss();

            // 3. 失败后可重试 & 准备中关闭面板不弹旧详情
            boolean[] failOnce = {true};
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            service.guestFactory = (items, paths, upload, route, text) -> {
                if (failOnce[0]) {
                    failOnce[0] = false;
                    throw new IOException("模拟准备失败");
                }
                entered.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                return new GuestTransfer(service, items, paths, upload, true, null, text);
            };
            activity.guestSharingUi.showPanel(null);
            Dialog config3 = ShadowDialog.getLatestDialog();
            findButton(config3, "开启临时传输").performClick();
            settleShares(service);
            assertTrue("准备失败应保留新建面板供重试", config3.isShowing());
            assertTrue("失败后主按钮应恢复可点", findButton(config3, "开启临时传输").isEnabled());

            // 再次点击开启，准备中关闭面板 -> 过时回调不弹旧详情
            findButton(config3, "开启临时传输").performClick();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            config3.dismiss();
            release.countDown();
            settleShares(service);
            assertFalse("准备中关闭面板后过时回调不应再弹旧详情", ShadowDialog.getLatestDialog().isShowing());

            for (GuestTransfer server : service.guestHost.sessions.active()) service.guestHost.sessions.end(server);
            service.node = null;
        } finally {
            sc.destroy();
            assertTrue(service.guestCleanup.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    /** G02/G03/G04/G06/A02/U01: 端口占用、多原因暂停、损坏/过期清理、索引撤销失败、共享 URI 授权回收与明暗渲染。 */
    @Test public void pendingRecoveryPortBusyRevokeFailureAndGrantSharing() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = app.getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        GuestLink.index(app).edit().clear().commit();

        FileFeaturesTest.Docs docs = FileFeaturesTest.provider(app);
        docs.stableMetadata = true;
        String sharedName = "设置 · 共享文档 English 长文件名.txt";
        String sharedId = docs.createDocument("root", "text/plain", sharedName);
        Uri sharedUri = DocumentsContract.buildDocumentUri("feiq.documents", sharedId);
        byte[] sharedBytes = "shared-uri-payload-2026".getBytes(StandardCharsets.UTF_8);
        Files.write(docs.files.get(sharedId).toPath(), sharedBytes);

        String externalId = docs.createDocument("root", "text/plain", "外部原有授权.txt");
        Uri externalUri = DocumentsContract.buildDocumentUri("feiq.documents", externalId);
        Files.write(docs.files.get(externalId).toPath(), "ext".getBytes(StandardCharsets.UTF_8));
        app.getContentResolver().takePersistableUriPermission(externalUri, Intent.FLAG_GRANT_READ_URI_PERMISSION);

        String urlA;
        String urlB;
        int portB;

        // 第一轮：创建共用 sharedUri 的 A(2h) 和 B(不过期)
        ServiceController<ChatService> sc1 = Robolectric.buildService(ChatService.class).create();
        ChatService service1 = sc1.get();
        service1.networkFactory = manager -> new LanNetwork(manager, Collections::emptyList);
        service1.guestFactory = (items, paths, upload, route, text) ->
                new GuestTransfer(service1, items, paths, upload, true, null, text);
        try (LanNode node1 = new LanNode(TestPorts.chat(), true, "rec1", "host", "测试", "", quietListener())) {
            node1.start();
            service1.node = node1;
            GuestTransfer.saveConfig(app, "2", GuestTransfer.UNIT_HOURS, false, true);
            service1.startGuest(Collections.singletonList(sharedUri), false, true, ok -> assertTrue(ok));
            settleShares(service1);
            GuestTransfer a = service1.guestHost.sessions.active().get(0);
            urlA = a.url("127.0.0.1");

            GuestTransfer.saveConfig(app, "", GuestTransfer.UNIT_NEVER, true, false);
            service1.startGuest(Collections.singletonList(sharedUri), true, false, ok -> assertTrue(ok));
            settleShares(service1);
            GuestTransfer b = service1.guestHost.sessions.active().get(0);
            urlB = b.url("127.0.0.1");
            portB = b.port();
            service1.node = null;
        } finally {
            sc1.destroy();
            assertTrue(service1.guestCleanup.awaitTermination(5, TimeUnit.SECONDS));
        }

        // G06：额外写入一条缺失 JSON 的损坏索引 ID 和一条已过期记录
        String corruptId = UUID.randomUUID().toString();
        GuestLink.index(app).edit().putStringSet(corruptId, Collections.emptySet()).commit();
        String expiredId = UUID.randomUUID().toString();
        JSONObject expiredJson = new JSONObject()
                .put("token", "a".repeat(64)).put("port", TestPorts.chat())
                .put("until", System.currentTimeMillis() - 60_000L).put("network", "loopback")
                .put("upload", true).put("text", false).put("files", new org.json.JSONArray());
        Files.write(new File(app.getNoBackupFilesDir(), "guest-" + expiredId + ".json").toPath(),
                expiredJson.toString().getBytes(StandardCharsets.UTF_8));
        GuestLink.index(app).edit().putStringSet(expiredId, Collections.emptySet()).commit();

        // 第二轮：独立占用 B 原端口再启动恢复（G02 + G04 + G06 + A02 + U01）
        try (ServerSocket blocker = new ServerSocket()) {
            blocker.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), portB), 16);
            ServiceController<ChatService> sc2 = Robolectric.buildService(ChatService.class).create();
            ChatService service2 = sc2.get();
            service2.networkFactory = manager -> new LanNetwork(manager, Collections::emptyList);
            Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                    new ComponentName(app, ChatService.class), service2.onBind(new Intent()));
            try (LanNode node2 = new LanNode(TestPorts.chat(), true, "rec2", "host", "测试", "", quietListener());
                 ActivityController<MainActivity> ac2 = Robolectric.buildActivity(MainActivity.class).setup()) {
                node2.start();
                service2.node = node2;
                GuestSessions sessions = service2.guestHost.sessions;
                sessions.restore();
                settleShares(service2);

                // G06：过期记录自动撤销，不开放
                assertFalse("已过期记录未清理", GuestLink.index(app).contains(expiredId));
                // G02：默认列表只有 A（1 条），待恢复有 B（占用）和 corruptId（损坏）
                assertEquals(1, sessions.active().size());
                assertEquals(urlA, sessions.active().get(0).url("127.0.0.1"));
                assertArrayEquals(sharedBytes, httpDownloadFirstFile(sessions.active().get(0)));
                assertEquals(2, sessions.suspended().size());

                MainActivity activity = ac2.get();
                try {
                    I18n.setLanguage(I18n.EN);
                    activity.guestSharingUi.showPanel(sessions.active().get(0));
                    Dialog detail = ShadowDialog.getLatestDialog();
                    assertTrue(hasText(detail, sharedName));
                    detail.dismiss();
                    activity.guestSharingUi.showGuest();
                    Dialog active = ShadowDialog.getLatestDialog();
                    assertTrue(hasText(active, sharedName));
                    active.dismiss();
                    new GuestListUi(activity, service2).showSuspended();
                    Dialog pending = ShadowDialog.getLatestDialog();
                    assertTrue(hasText(pending, sharedName + " · Port " + portB));
                    pending.dismiss();
                } finally {
                    I18n.setLanguage(I18n.ZH);
                }
                activity.guestSharingUi.showGuest();
                Dialog listDialog = ShadowDialog.getLatestDialog();
                assertTrue("默认列表标题应显示开放数 1", hasText(listDialog, "分享列表 · 1"));
                assertNotNull("默认列表应显示独立待恢复入口", findButton(listDialog, "待恢复 · 2"));
                screenshot(listDialog, "android-g02-active-light");

                // 进入待恢复视图
                findButton(listDialog, "待恢复 · 2").performClick();
                assertTrue(hasText(listDialog, "待恢复分享 · 2"));
                assertTrue(hasText(listDialog, "端口 " + portB));
                assertTrue(hasText(listDialog, "占用"));
                assertNull("待恢复视图不能提供复制链接", findButton(listDialog, "复制链接"));
                assertNull("待恢复视图不能提供查看详情", findButton(listDialog, "查看详情"));
                screenshot(listDialog, "android-g02-pending-light");

                // G04 + A02：索引撤销提交失败时，当前弹窗显示可见错误、定时刷新不抹去、授权保留
                boolean[] failRevoke = {true};
                SharedPreferences realIndex = app.getSharedPreferences("guest_links", Context.MODE_PRIVATE);
                GuestLink.indexOverride = ctx -> failingCommitPrefs(realIndex, failRevoke);
                findButton(listDialog, "清理记录").performClick();
                assertTrue("待恢复撤销失败应在当前弹窗显示错误", hasText(listDialog, "分享未结束"));
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
                assertTrue("定时刷新不能抹去错误提示", hasText(listDialog, "分享未结束"));
                assertTrue("撤销失败应保留坏记录", GuestLink.index(app).contains(corruptId));

                // 解除故障 -> 损坏项按可信 ID 清理成功
                failRevoke[0] = false;
                findButton(listDialog, "清理记录").performClick();
                assertFalse("损坏记录应已撤销", GuestLink.index(app).contains(corruptId));
                assertEquals(1, sessions.suspended().size());

                // 释放端口前尝试重试不换端口；释放端口后重试 B 按原链接恢复一次
                String pendingId = sessions.suspended().get(0).id;
                Button pendingEnd = findButton(listDialog, "结束分享");
                failRevoke[0] = true;
                pendingEnd.performClick();
                assertTrue(hasText(listDialog, "分享未结束"));
                assertTrue(realIndex.contains(pendingId));
                assertArrayEquals(sharedBytes, httpDownloadFirstFile(sessions.active().get(0)));
                failRevoke[0] = false;
                findButton(listDialog, "重试恢复").performClick();
                settleShares(service2);
                assertEquals(1, sessions.active().size());
                blocker.close();
                findButton(listDialog, "重试恢复").performClick();
                settleShares(service2);
                assertEquals("释放端口后 B 应恢复", 2, sessions.active().size());
                assertTrue(sessions.suspended().isEmpty());
                GuestTransfer restoredB = sessions.active().stream()
                        .filter(s -> s.port() == portB).findFirst().orElseThrow();
                assertEquals("B 应按原链接恢复", urlB, restoredB.url("127.0.0.1"));

                // G04 开放项撤销失败 -> 列表显示错误，开放项仍可读，解除后成功撤销 B，A 仍可读 sharedUri
                findButton(listDialog, "开放中 · 2").performClick();
                failRevoke[0] = true;
                findButton(listDialog, "结束分享").performClick();
                assertTrue("开放项撤销失败应在列表显示错误", hasText(listDialog, "分享未结束"));
                assertEquals("撤销失败不应移除开放项", 2, sessions.active().size());
                screenshot(listDialog, "android-g04-error-light");

                failRevoke[0] = false;
                // 恢复已经发布，待恢复页的结束点击才送达。索引与当前监听必须一起撤销。
                pendingEnd.performClick();
                settleShares(service2);
                assertFalse(realIndex.contains(pendingId));
                assertFalse("从待恢复旧行结束后仍可访问", restoredB.active());
                try (ServerSocket released = new ServerSocket()) {
                    released.bind(new InetSocketAddress("127.0.0.1", portB));
                }
                // A02：B 已结束，A 仍引用 sharedUri，授权保留且 A 可读
                assertEquals(1, sessions.active().size());
                assertArrayEquals(sharedBytes, httpDownloadFirstFile(sessions.active().get(0)));
                assertTrue(app.getContentResolver().getPersistedUriPermissions().stream()
                        .anyMatch(p -> p.getUri().equals(sharedUri) && p.isReadPermission()));

                // 结束最后一条 A -> 访客自有 sharedUri 回收，外部 externalUri 保留
                assertTrue(sessions.end(sessions.active().get(0)));
                assertTrue(sessions.active().isEmpty());
                assertFalse("最后引用消失后应回收访客自有权限", app.getContentResolver().getPersistedUriPermissions().stream()
                        .anyMatch(p -> p.getUri().equals(sharedUri)));
                assertTrue("外部原有授权必须保留", app.getContentResolver().getPersistedUriPermissions().stream()
                        .anyMatch(p -> p.getUri().equals(externalUri)));

                listDialog.dismiss();
                // U01：弹窗关闭后推进计时器不崩溃
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
                service2.node = null;
            } finally {
                sc2.destroy();
                assertTrue(service2.guestCleanup.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }

    /** G03: 只有暂停项（多原因并存）时 Android 直接进新建页，页内有待恢复入口，逐条结束且清空后无残留错误。 */
    @Test public void g03OnlySuspendedOpensNewConfigWithPendingEntry() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = app.getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).putBoolean("connection_enabled", false)
                .putBoolean("dark_mode", true).commit();
        GuestLink.index(app).edit().clear().commit();

        // 构造两条不同原因的暂停项：一条网络不匹配，一条原文件丢失
        String idNet = UUID.randomUUID().toString();
        JSONObject netJson = new JSONObject()
                .put("token", "b".repeat(64)).put("port", TestPorts.chat())
                .put("until", 0L).put("network", "other-wifi-network")
                .put("upload", true).put("text", false).put("files", new org.json.JSONArray());
        Files.write(new File(app.getNoBackupFilesDir(), "guest-" + idNet + ".json").toPath(),
                netJson.toString().getBytes(StandardCharsets.UTF_8));
        GuestLink.index(app).edit().putStringSet(idNet, Collections.emptySet()).commit();

        String idFile = UUID.randomUUID().toString();
        org.json.JSONArray filesArr = new org.json.JSONArray().put(new JSONObject()
                .put("uri", "content://feiq.documents/document/missing-doc")
                .put("name", "已删文件.txt").put("size", 10).put("modified", 1L).put("identity", "x"));
        JSONObject fileJson = new JSONObject()
                .put("token", "c".repeat(64)).put("port", TestPorts.chat())
                .put("until", 0L).put("network", "loopback")
                .put("upload", false).put("text", false).put("files", filesArr);
        Files.write(new File(app.getNoBackupFilesDir(), "guest-" + idFile + ".json").toPath(),
                fileJson.toString().getBytes(StandardCharsets.UTF_8));
        GuestLink.index(app).edit().putStringSet(idFile, Collections.emptySet()).commit();

        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        service.networkFactory = manager -> new LanNetwork(manager, Collections::emptyList);
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(app, ChatService.class), service.onBind(new Intent()));
        try (LanNode node = new LanNode(TestPorts.chat(), true, "g03", "host", "测试", "", quietListener());
             ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
            node.start();
            service.node = node;
            MainActivity activity = ac.get();
            // 先在恢复完成前打开新建页，再触发恢复 -> 验证后台扫描完成后页内待恢复入口自动出现
            activity.guestSharingUi.showGuest();
            Dialog config = ShadowDialog.getLatestDialog();
            assertNotNull("只有暂停项应直接进新建页", findButton(config, "开启临时传输"));

            service.guestHost.sessions.restore();
            settleShares(service);
            assertEquals(0, service.guestHost.sessions.active().size());
            assertEquals(2, service.guestHost.sessions.suspended().size());
            assertNotNull("后台扫描完成后新建页应出现待恢复入口", findButton(config, "待恢复 · 2"));
            screenshot(config, "android-g03-config-with-pending-dark");

            // 点进待恢复管理视图，两条原因独立
            findButton(config, "待恢复 · 2").performClick();
            Dialog pendingDialog = ShadowDialog.getLatestDialog();
            assertTrue(hasText(pendingDialog, "待恢复分享 · 2"));
            assertTrue(hasText(pendingDialog, "等待原局域网和地址恢复"));
            screenshot(pendingDialog, "android-g03-pending-dark");

            // 逐条结束两条记录，清空后无残留错误
            service.guestHost.sessions.endSuspended(idFile);
            assertEquals(1, service.guestHost.sessions.suspended().size());
            service.guestHost.sessions.endSuspended(idNet);
            assertTrue(service.guestHost.sessions.suspended().isEmpty());
            assertNull("清空后不应残留错误", service.guestHost.sessions.notice);
            // G06：暂停中的有限分享到期后重试，仅允许清理，不能续命
            String soonId = UUID.randomUUID().toString();
            JSONObject soonJson = new JSONObject()
                    .put("token", "d".repeat(64)).put("port", TestPorts.chat())
                    .put("until", System.currentTimeMillis() + 300L).put("network", "other-wifi-pause")
                    .put("upload", true).put("text", false).put("files", new org.json.JSONArray());
            Files.write(new File(app.getNoBackupFilesDir(), "guest-" + soonId + ".json").toPath(),
                    soonJson.toString().getBytes(StandardCharsets.UTF_8));
            GuestLink.index(app).edit().putStringSet(soonId, Collections.emptySet()).commit();
            service.guestHost.sessions.restore();
            settleShares(service);
            assertEquals(1, service.guestHost.sessions.suspended().size());
            Thread.sleep(450);
            List<GuestSessions.SuspendedShare> projected = service.guestHost.sessions.suspended();
            assertEquals(1, projected.size());
            assertTrue("暂停中的有限分享到期后应即时标记为到期", projected.get(0).expired);
            assertFalse("到期项不能重试恢复", projected.get(0).canRetryAt(System.currentTimeMillis()));
            service.guestHost.sessions.retry(soonId);
            settleShares(service);
            assertTrue("到期项重试应清理且不得续命", service.guestHost.sessions.active().isEmpty());
            assertFalse("到期项应已从索引撤销", GuestLink.index(app).contains(soonId));
            pendingDialog.dismiss();
            service.node = null;
        } finally {
            sc.destroy();
            assertTrue(service.guestCleanup.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    /** A03 + G05: HTTP 流量后立即挂起恢复、绑定后停在主线程发布前触发新一轮挂起恢复、以及发布前撤销不复活。 */
    @Test public void a03AndG05PortHandoverAndStalePublishRace() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = app.getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        GuestLink.index(app).edit().clear().commit();

        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        service.networkFactory = manager -> new LanNetwork(manager, Collections::emptyList);
        service.guestFactory = (items, paths, upload, route, text) ->
                new GuestTransfer(service, items, paths, upload, true, null, text);
        try (LanNode node = new LanNode(TestPorts.chat(), true, "a03", "host", "测试", "", quietListener())) {
            node.start();
            service.node = node;
            GuestSessions sessions = service.guestHost.sessions;
            GuestTransfer.saveConfig(app, "", GuestTransfer.UNIT_NEVER, true, true);
            service.startGuest(Collections.emptyList(), true, true, ok -> assertTrue(ok));
            settleShares(service);
            GuestTransfer first = sessions.active().get(0);
            int originalPort = first.port();
            String originalUrl = first.url("127.0.0.1");

            // 1. 通过原链接完成一次真实 HTTP 读取，立即挂起并恢复（验证地址复用与端口交接）
            assertTrue(new JSONObject(httpGetGuest(first)).getBoolean("upload"));
            sessions.suspend();
            sessions.restore();
            settleShares(service);
            assertEquals("HTTP 流量后立即恢复应成功且仅 1 个实例", 1, sessions.active().size());
            assertEquals(originalUrl, sessions.active().get(0).url("127.0.0.1"));
            assertTrue(new JSONObject(httpGetGuest(sessions.active().get(0))).getBoolean("upload"));

            // 2. 让绑定成功的任务停在主线程发布前，触发下一轮挂起和恢复
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            boolean[] pausedOnce = {false};
            sessions.beforeMainPublishHook = () -> {
                if (!pausedOnce[0]) {
                    pausedOnce[0] = true;
                    entered.countDown();
                    try { release.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
            };
            sessions.suspend();
            sessions.restore();
            assertTrue("未进入绑定后发布前屏障", entered.await(5, TimeUnit.SECONDS));
            // 触发下一轮挂起和恢复，然后放行旧任务
            sessions.suspend();
            sessions.restore();
            release.countDown();
            settleShares(service);
            sessions.beforeMainPublishHook = null;
            assertEquals("新一轮恢复应成功且仅 1 个实例", 1, sessions.active().size());
            assertEquals(originalUrl, sessions.active().get(0).url("127.0.0.1"));
            assertTrue("最新实例原端口应可读", new JSONObject(httpGetGuest(sessions.active().get(0))).getBoolean("upload"));

            // 单条重试已经绑定但尚未发布时，全量恢复必须合并并补跑其余分享。
            String firstId = GuestLink.index(app).getAll().keySet().iterator().next();
            service.startGuest(Collections.emptyList(), true, false, ok -> assertTrue(ok));
            settleShares(service);
            assertEquals(2, sessions.active().size());
            sessions.suspend();
            CountDownLatch bound = new CountDownLatch(1);
            CountDownLatch resume = new CountDownLatch(1);
            sessions.beforeMainPublishHook = () -> {
                bound.countDown();
                try {
                    assertTrue(resume.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            };
            try {
                sessions.retry(firstId);
                assertTrue(bound.await(5, TimeUnit.SECONDS));
                sessions.restore();
                sessions.restore();
            } finally {
                sessions.beforeMainPublishHook = null;
                resume.countDown();
            }
            settleShares(service);
            assertFalse(sessions.isRestoring());
            assertEquals(2, sessions.active().size());
            GuestTransfer other = sessions.active().stream().filter(item -> item.port() != originalPort).findFirst().get();
            assertTrue(new JSONObject(httpGetGuest(other)).getBoolean("upload"));
            assertTrue(sessions.end(other));
            settleShares(service);

            // 3. G05：绑定后发布前主线程撤销目标项，放行后不得复活且原端口释放
            String targetId = GuestLink.index(app).getAll().keySet().iterator().next();
            CountDownLatch g05Entered = new CountDownLatch(1);
            CountDownLatch g05Release = new CountDownLatch(1);
            sessions.beforeMainPublishHook = () -> {
                g05Entered.countDown();
                try { g05Release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            };
            sessions.suspend();
            sessions.retry(targetId);
            sessions.retry(targetId); // 连续重复点击应被去重
            assertTrue(g05Entered.await(5, TimeUnit.SECONDS));
            sessions.endSuspended(targetId);
            g05Release.countDown();
            settleShares(service);
            sessions.beforeMainPublishHook = null;
            assertTrue("旧恢复任务不得复活已撤销分享", sessions.active().isEmpty());
            assertTrue("旧恢复任务不得残留待恢复", sessions.suspended().isEmpty());
            // 原端口已真正释放
            try (ServerSocket checkFree = new ServerSocket()) {
                checkFree.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), originalPort), 16);
            }
            service.node = null;
        } finally {
            sc.destroy();
            assertTrue(service.guestCleanup.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void offlineMergedRestoreDoesNotLeakIntoNextSingleRetry() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        GuestSessions sessions = service.guestHost.sessions;
        try {
            service.node = new LanNode(TestPorts.chat(), true, "guest", "host", "测试", "", quietListener());
            org.robolectric.util.ReflectionHelpers.setField(service.node, "networkAvailable", true);
            try (GuestTransfer first = new GuestTransfer(service, List.of(), true, true);
                 GuestTransfer second = new GuestTransfer(service, List.of(), true, true)) {
                GuestLink.prepare(service, first, null, List.of()).publish(service, List.of());
                GuestLink.prepare(service, second, null, List.of()).publish(service, List.of());
                service.connections.updateNetworkStatus(true, "");
                settleShares(service);
            }
            List<GuestSessions.SuspendedShare> paused = sessions.suspended();
            assertEquals(2, paused.size());
            sessions.retry(paused.get(0).id);
            sessions.restore();
            org.robolectric.util.ReflectionHelpers.setField(service.node, "networkAvailable", false);
            service.connections.updateNetworkStatus(false, "等待局域网");
            settleShares(service);
            assertTrue(sessions.active().isEmpty());
            org.robolectric.util.ReflectionHelpers.setField(service.node, "networkAvailable", true);
            service.networkReady = true;
            assertFalse(sessions.isRestoring());
            sessions.retry(paused.get(0).id);
            settleShares(service);
            assertEquals(1, sessions.active().size());
            assertEquals(paused.get(0).port, sessions.active().get(0).port());
            assertEquals(paused.get(1).id, sessions.suspended().get(0).id);
        } finally {
            controller.destroy();
            assertTrue(service.guestCleanup.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    /** A04: guestCleanup 和 guestTasks 分别拒绝任务时无未处理异常、无脏标记、新服务重建可正常恢复。 */
    @Test public void a04QueueRejectionLeavesCleanStateAndAllowsServiceRebuild() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = app.getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        GuestLink.index(app).edit().clear().commit();

        String savedUrl;
        // 先创建一条持久分享
        ServiceController<ChatService> sc0 = Robolectric.buildService(ChatService.class).create();
        ChatService service0 = sc0.get();
        service0.networkFactory = manager -> new LanNetwork(manager, Collections::emptyList);
        service0.guestFactory = (items, paths, upload, route, text) ->
                new GuestTransfer(service0, items, paths, upload, true, null, text);
        try (LanNode node0 = new LanNode(TestPorts.chat(), true, "a04-0", "host", "测试", "", quietListener())) {
            node0.start();
            service0.node = node0;
            GuestTransfer.saveConfig(app, "", GuestTransfer.UNIT_NEVER, true, false);
            service0.startGuest(Collections.emptyList(), true, false, ok -> assertTrue(ok));
            settleShares(service0);
            savedUrl = service0.guestHost.sessions.active().get(0).url("127.0.0.1");
            service0.node = null;
        } finally {
            sc0.destroy();
            assertTrue(service0.guestCleanup.awaitTermination(5, TimeUnit.SECONDS));
        }

        // 1. guestCleanup 拒绝任务
        ServiceController<ChatService> sc1 = Robolectric.buildService(ChatService.class).create();
        ChatService service1 = sc1.get();
        service1.networkFactory = manager -> new LanNetwork(manager, Collections::emptyList);
        try (LanNode node1 = new LanNode(TestPorts.chat(), true, "a04-1", "host", "测试", "", quietListener())) {
            node1.start();
            service1.node = node1;
            service1.guestCleanup.shutdownNow();
            service1.guestHost.sessions.restore();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse("guestCleanup 拒绝后不应残留恢复中标记", service1.guestHost.sessions.isRestoring());
            assertTrue("不应产生未归属监听", service1.guestHost.sessions.active().isEmpty());
            assertEquals("持久授权应完好保留", 1, GuestLink.index(app).getAll().size());
            service1.node = null;
        } finally {
            sc1.destroy();
        }

        // 2. guestTasks 拒绝任务
        ServiceController<ChatService> sc2 = Robolectric.buildService(ChatService.class).create();
        ChatService service2 = sc2.get();
        service2.networkFactory = manager -> new LanNetwork(manager, Collections::emptyList);
        try (LanNode node2 = new LanNode(TestPorts.chat(), true, "a04-2", "host", "测试", "", quietListener())) {
            node2.start();
            service2.node = node2;
            service2.guestTasks.shutdownNow();
            service2.guestHost.sessions.restore();
            service2.guestCleanup.submit(() -> { }).get(5, TimeUnit.SECONDS);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse("guestTasks 拒绝后不应残留恢复中标记", service2.guestHost.sessions.isRestoring());
            assertTrue(service2.guestHost.sessions.active().isEmpty());
            assertEquals(1, GuestLink.index(app).getAll().size());
            service2.node = null;
        } finally {
            sc2.destroy();
            assertTrue(service2.guestCleanup.awaitTermination(5, TimeUnit.SECONDS));
        }

        // 3. 新服务重建后下一次有效恢复可成功
        ServiceController<ChatService> sc3 = Robolectric.buildService(ChatService.class).create();
        ChatService service3 = sc3.get();
        service3.networkFactory = manager -> new LanNetwork(manager, Collections::emptyList);
        try (LanNode node3 = new LanNode(TestPorts.chat(), true, "a04-3", "host", "测试", "", quietListener())) {
            node3.start();
            service3.node = node3;
            service3.guestHost.sessions.restore();
            settleShares(service3);
            assertEquals(1, service3.guestHost.sessions.active().size());
            assertEquals(savedUrl, service3.guestHost.sessions.active().get(0).url("127.0.0.1"));
            assertTrue(service3.guestHost.sessions.end(service3.guestHost.sessions.active().get(0)));
            service3.node = null;
        } finally {
            sc3.destroy();
            assertTrue(service3.guestCleanup.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
