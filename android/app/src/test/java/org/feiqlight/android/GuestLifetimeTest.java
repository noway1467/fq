package org.feiqlight.android;

import android.app.Dialog;
import android.content.*;
import android.graphics.*;
import android.os.Looper;
import android.view.*;
import android.widget.*;
import org.feiqlight.android.core.*;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.android.controller.*;
import org.robolectric.shadows.ShadowDialog;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,qualifiers="w393dp-h750dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class GuestLifetimeTest {
    @Test public void repeatedPrepareReportsChunksAndCompletedSave() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        try (GuestTransfer server = new GuestTransfer(context, Collections.emptyList(), true, true)) {
            byte[] metadata = new JSONObject().put("name", "status.bin").put("size", 1)
                    .put("requestId", "c".repeat(32)).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String id = upload(server, "/api/prepare", metadata, true).getString("id");
            upload(server, "/api/chunk?id=" + id + "&offset=0", new byte[]{1}, false);
            JSONObject partial = upload(server, "/api/prepare", metadata, true);
            assertEquals(1, partial.getLong("offset"));
            assertFalse(partial.getBoolean("complete"));
            upload(server, "/api/finish?id=" + id, new byte[0], true);
            assertTrue(upload(server, "/api/prepare", metadata, true).getBoolean("complete"));
        }
    }

    private static JSONObject upload(GuestTransfer server, String path, byte[] body, boolean json) throws Exception {
        HttpURLConnection request = (HttpURLConnection)new URL("http://127.0.0.1:" + server.port() + path)
                .openConnection(java.net.Proxy.NO_PROXY);
        try {
            request.setConnectTimeout(3000);
            request.setReadTimeout(5000);
            request.setDoOutput(true);
            request.setRequestProperty("X-FQ-Guest", server.token);
            request.setRequestProperty("Content-Type", json ? "application/json" : "application/octet-stream");
            try (OutputStream out = request.getOutputStream()) { out.write(body); }
            assertEquals(200, request.getResponseCode());
            try (InputStream in = request.getInputStream()) {
                return new JSONObject(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        } finally { request.disconnect(); }
    }
    @Test public void stopDuringExportKeepsCompleteUploadInReceivedList() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        byte[] bytes = {2, 4, 6};
        try (GuestTransfer server = new GuestTransfer(context, Collections.emptyList(), true, true)) {
            byte[] meta = new JSONObject().put("name", "stop.bin").put("size", bytes.length).toString()
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            String id = upload(server, "/api/prepare", meta, true).getString("id");
            upload(server, "/api/chunk?id=" + id + "&offset=0", bytes, false);
            server.saveUpload = (file, name, relative, task) -> {
                server.requestStop();
                throw new IOException("系统导出已停止");
            };
            HttpURLConnection finish = (HttpURLConnection)new URL("http://127.0.0.1:" + server.port()
                    + "/api/finish?id=" + id).openConnection(java.net.Proxy.NO_PROXY);
            try {
                finish.setRequestMethod("POST");
                finish.setRequestProperty("X-FQ-Guest", server.token);
                finish.setDoOutput(true);
                finish.getOutputStream().close();
                assertEquals(410, finish.getResponseCode());
            } finally { finish.disconnect(); }
            server.close();
            assertEquals("stop.bin", context.getSharedPreferences("guest_received", 0).getString(id, ""));
            assertArrayEquals(bytes, java.nio.file.Files.readAllBytes(new File(context.getFilesDir(), "received/" + id).toPath()));
        }
    }
    private static Object field(Object target,String name)throws Exception {Field f=target.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(target);}
    private static void set(Object target,String name,Object value)throws Exception {Field f=target.getClass().getDeclaredField(name);f.setAccessible(true);f.set(target,value);}
    private static void invoke(Object target,String name)throws Exception {Method method=target.getClass().getDeclaredMethod(name);method.setAccessible(true);method.invoke(target);}
    private static List<View> views(View parent){List<View> result=new ArrayList<>();result.add(parent);if(parent instanceof ViewGroup)for(int i=0;i<((ViewGroup)parent).getChildCount();i++)result.addAll(views(((ViewGroup)parent).getChildAt(i)));return result;}
    private static Button button(Dialog dialog,String caption){return (Button)views(dialog.getWindow().getDecorView()).stream().filter(v->v instanceof Button&&caption.contentEquals(((Button)v).getText())).findFirst().orElseThrow();}
    private static EditText input(Dialog dialog){return (EditText)views(dialog.getWindow().getDecorView()).stream().filter(v->"链接有效期".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().orElseThrow();}
    private static Button unitButton(Dialog dialog){return (Button)views(dialog.getWindow().getDecorView()).stream().filter(v->"链接有效期单位".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().orElseThrow();}
    private static void settle(ChatService service)throws Exception {for(int i=0;i<3;i++){((ExecutorService)field(service,"io")).submit(()->{}).get(5,TimeUnit.SECONDS);Shadows.shadowOf(Looper.getMainLooper()).idle();}}
    private static HttpURLConnection request(GuestTransfer server,String token)throws Exception {HttpURLConnection connection=(HttpURLConnection)new URL("http://127.0.0.1:"+server.port()+"/api/guest").openConnection(java.net.Proxy.NO_PROXY);connection.setConnectTimeout(3000);connection.setReadTimeout(3000);connection.setRequestProperty("X-FQ-Guest",token);return connection;}
    private static void postText(GuestTransfer server,String text)throws Exception {
        HttpURLConnection connection=(HttpURLConnection)new URL("http://127.0.0.1:"+server.port()+"/api/text").openConnection(java.net.Proxy.NO_PROXY);
        connection.setConnectTimeout(3000);connection.setReadTimeout(3000);connection.setRequestMethod("POST");connection.setDoOutput(true);connection.setRequestProperty("X-FQ-Guest",server.token);connection.setRequestProperty("Content-Type","application/json");
        byte[] body=new JSONObject().put("text",text).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);connection.setFixedLengthStreamingMode(body.length);
        try{try(OutputStream out=connection.getOutputStream()){out.write(body);}assertEquals(200,connection.getResponseCode());}finally{connection.disconnect();}
    }
    private static void screenshot(Dialog dialog,String name)throws Exception {
        View view=dialog.getWindow().getDecorView();int width=786,height=1400;
        view.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.AT_MOST));view.layout(0,0,width,view.getMeasuredHeight());
        Bitmap bitmap=Bitmap.createBitmap(width,Math.max(1,view.getHeight()),Bitmap.Config.ARGB_8888);view.draw(new Canvas(bitmap));
        File directory=new File(System.getProperty("feiq.previewDir"));assertTrue(directory.isDirectory()||directory.mkdirs());try(OutputStream out=new FileOutputStream(new File(directory,name+".png"))){assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,out));}bitmap.recycle();
    }
    @Test public void preferencesAndActualHttpLifetime()throws Exception {
        Context context=RuntimeEnvironment.getApplication();SharedPreferences prefs=context.getSharedPreferences("settings",0);prefs.edit().clear().commit();
        assertEquals(60,GuestTransfer.lifetimeMinutes(context));
        assertEquals(GuestTransfer.UNIT_MINUTES,GuestTransfer.lifetimeUnit(context));
        assertFalse(GuestTransfer.allowUpload(context));
        assertFalse(GuestTransfer.allowText(context));
        for(int invalid:new int[]{-1,0,GuestTransfer.MAX_LIFETIME_MINUTES+1,Integer.MAX_VALUE}){prefs.edit().putInt(GuestTransfer.LIFETIME_KEY,invalid).commit();assertEquals(60,GuestTransfer.lifetimeMinutes(context));}
        prefs.edit().putString(GuestTransfer.LIFETIME_KEY,"bad").commit();assertEquals(60,GuestTransfer.lifetimeMinutes(context));prefs.edit().remove(GuestTransfer.LIFETIME_KEY).commit();
        for(String invalid:new String[]{"","0","-1","1.5","abc","999999999999"}) {
            try{GuestTransfer.saveLifetime(context,invalid);fail("接受非法有效期 "+invalid);}catch(IllegalArgumentException expected){assertTrue(expected.getMessage().contains("整数"));}
            assertEquals(60,GuestTransfer.lifetimeMinutes(context));
        }
        // 验证分钟、小时、天数、不过期与开关持久化
        GuestTransfer.saveConfig(context,"2",GuestTransfer.UNIT_HOURS,true,true);
        assertEquals(120,GuestTransfer.lifetimeMinutes(context));
        assertEquals(GuestTransfer.UNIT_HOURS,GuestTransfer.lifetimeUnit(context));
        assertEquals("2",GuestTransfer.lifetimeDisplayValue(context));
        assertTrue(GuestTransfer.allowUpload(context));
        assertTrue(GuestTransfer.allowText(context));
        GuestTransfer.saveLifetime(context,"60",GuestTransfer.UNIT_DAYS);
        assertEquals(60*1440,GuestTransfer.lifetimeMinutes(context));
        assertEquals(GuestTransfer.UNIT_DAYS,GuestTransfer.lifetimeUnit(context));
        assertEquals("60",GuestTransfer.lifetimeDisplayValue(context));
        try(GuestTransfer longServer=new GuestTransfer(context,Collections.emptyList(),true,true,true)) {
            assertTrue(longServer.active());assertFalse(longServer.neverExpires);assertEquals(60*1440,longServer.remainingMinutes());
        }
        GuestTransfer.saveLifetime(context,"",GuestTransfer.UNIT_NEVER);
        assertEquals(0,GuestTransfer.lifetimeMinutes(context));
        assertEquals(GuestTransfer.UNIT_NEVER,GuestTransfer.lifetimeUnit(context));
        try(GuestTransfer neverServer=new GuestTransfer(context,Collections.emptyList(),true,true,true)) {
            assertTrue(neverServer.active());assertTrue(neverServer.neverExpires);assertEquals(-1L,neverServer.remainingMinutes());
            HttpURLConnection connection=request(neverServer,neverServer.token);assertEquals(200,connection.getResponseCode());
            String body;try(InputStream stream=connection.getInputStream()){body=new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);}connection.disconnect();
            JSONObject json=new JSONObject(body);
            assertTrue(json.getBoolean("neverExpires"));assertTrue(json.isNull("until"));assertTrue(json.isNull("remainingMilliseconds"));
        }
        // 写盘失败故障注入：commit() 失败必须回滚内存键，恢复后重投成功
        Context failingContext=new ContextWrapper(context) {
            @Override public SharedPreferences getSharedPreferences(String name,int mode) {
                SharedPreferences real=super.getSharedPreferences(name,mode);
                return new SharedPreferences() {
                    public Map<String,?> getAll(){return real.getAll();}
                    public String getString(String k,String d){return real.getString(k,d);}
                    public Set<String> getStringSet(String k,Set<String> d){return real.getStringSet(k,d);}
                    public int getInt(String k,int d){return real.getInt(k,d);}
                    public long getLong(String k,long d){return real.getLong(k,d);}
                    public float getFloat(String k,float d){return real.getFloat(k,d);}
                    public boolean getBoolean(String k,boolean d){return real.getBoolean(k,d);}
                    public boolean contains(String k){return real.contains(k);}
                    public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l){}
                    public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l){}
                    public Editor edit() {
                        Editor inner=real.edit();
                        return new Editor() {
                            public Editor putString(String k,String v){inner.putString(k,v);return this;}
                            public Editor putStringSet(String k,Set<String> v){inner.putStringSet(k,v);return this;}
                            public Editor putInt(String k,int v){inner.putInt(k,v);return this;}
                            public Editor putLong(String k,long v){inner.putLong(k,v);return this;}
                            public Editor putFloat(String k,float v){inner.putFloat(k,v);return this;}
                            public Editor putBoolean(String k,boolean v){inner.putBoolean(k,v);return this;}
                            public Editor remove(String k){inner.remove(k);return this;}
                            public Editor clear(){inner.clear();return this;}
                            public void apply(){inner.apply();}
                            public boolean commit(){inner.commit();return false;}
                        };
                    }
                };
            }
        };
        try{GuestTransfer.saveConfig(failingContext,"15",GuestTransfer.UNIT_MINUTES,false,false);fail("写失败未抛异常");}catch(IOException expected){}
        assertEquals(0,GuestTransfer.lifetimeMinutes(context));
        assertEquals(GuestTransfer.UNIT_NEVER,GuestTransfer.lifetimeUnit(context));
        assertTrue(GuestTransfer.allowUpload(context));
        assertTrue(GuestTransfer.allowText(context));
        String oldToken=null;
        for(int minutes:new int[]{1,60,120,1440}) {
            GuestTransfer.saveLifetime(context,Integer.toString(minutes));prefs.edit().putBoolean("notifications",false).commit();assertEquals(minutes,GuestTransfer.lifetimeMinutes(context.createPackageContext(context.getPackageName(),0)));
            try(GuestTransfer server=new GuestTransfer(context,Collections.emptyList(),true,true,true)) {
                assertTrue(server.active());assertEquals(minutes,server.remainingMinutes());assertTrue(server.until-System.currentTimeMillis()>minutes*60000L-3000);assertTrue(server.until-System.currentTimeMillis()<=minutes*60000L);
                HttpURLConnection connection=request(server,server.token);assertEquals(200,connection.getResponseCode());String body;try(InputStream stream=connection.getInputStream()){body=new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);}connection.disconnect();assertEquals(server.until,java.time.Instant.parse(new JSONObject(body).getString("until")).toEpochMilli());
                connection=request(server,oldToken==null?"0".repeat(64):oldToken);assertEquals(403,connection.getResponseCode());connection.disconnect();oldToken=server.token;
                server.publishText("到期清空");postText(server,"收件也清空");
                set(server,"deadline",System.nanoTime()-1);assertFalse(server.active());assertTrue(server.texts(true).isEmpty());assertTrue(server.texts(false).isEmpty());connection=request(server,server.token);assertEquals(410,connection.getResponseCode());connection.disconnect();
                server.close();assertFalse(server.active());
            }
        }
        ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();
        try {assertNull("已结束的分享不应在服务重建后恢复",controller.get().guestTransfer());}finally{controller.destroy();}
    }

    private static void settleShares(ChatService service) throws Exception {
        for (int i = 0; i < 3; i++) {
            service.guestCleanup.submit(() -> { }).get(5, TimeUnit.SECONDS);
            service.guestTasks.submit(() -> { }).get(5, TimeUnit.SECONDS);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }
    }

    @Test public void multipleSharesKeepOriginalLinksAndDeadlinesAcrossServiceRestart() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = app.getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        LanNode.Listener quiet = new LanNode.Listener() {
            public void peersChanged() { }
            public void error(String message) { }
            public void message(LanNode.Peer peer, LanNode.Message message, boolean update) { }
        };
        String original = null;
        long deadline = 0;
        FileFeaturesTest.Docs documents = FileFeaturesTest.provider(app);
        documents.stableMetadata = true;
        String fileId = documents.createDocument("root", "text/plain", "会议记录 English.txt");
        android.net.Uri file = android.provider.DocumentsContract.buildDocumentUri("feiq.documents", fileId);
        byte[] contents = "文档恢复".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.nio.file.Files.write(documents.files.get(fileId).toPath(), contents);
        for (int run = 0; run < 2; run++) {
            prefs.edit().putBoolean("dark_mode", run > 0).commit();
            ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
            ChatService service = sc.get();
            service.networkFactory = manager -> new LanNetwork(manager, Collections::emptyList);
            Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                    new ComponentName(app, ChatService.class), service.onBind(new Intent()));
            try (LanNode node = new LanNode(TestPorts.chat(), true, "guest-list", "host", "测试", "", quiet);
                 ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
                settle(service);
                node.start();
                service.node = node;
                GuestSessions sessions = service.guestHost.sessions;
                if (run == 0) {
                    service.guestFactory = (items, paths, upload, route, text) ->
                            new GuestTransfer(service, items, paths, upload, true, null, text);
                    GuestTransfer.saveConfig(app, "2", "hours", false, true);
                    service.startGuest(Collections.singletonList(file), false, true, success -> assertTrue(success));
                    settleShares(service);
                    GuestTransfer first = service.guestTransfer();
                    first.publishText("仅内存");
                    original = first.url("127.0.0.1");
                    deadline = first.until;
                    GuestTransfer.saveConfig(app, "", "never", true, false);
                    service.startGuest(Collections.singletonList(file), true, false, success -> assertTrue(success));
                } else sessions.restore();
                settleShares(service);
                assertEquals(sessions.notice, 2, sessions.active().size());
                GuestTransfer timed = sessions.active().stream().filter(item -> !item.neverExpires).findFirst().orElseThrow();
                GuestTransfer unlimited = sessions.active().stream().filter(item -> item.neverExpires).findFirst().orElseThrow();
                assertEquals(original, timed.url("127.0.0.1"));
                assertEquals(deadline, timed.until);
                HttpURLConnection response = request(timed, timed.token);
                try (InputStream input = response.getInputStream()) {
                    String body = new String(input.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                    String download = new JSONObject(body).getJSONArray("files").getJSONObject(0).getString("id");
                    URL url = new URL("http://127.0.0.1:" + timed.port() + "/file?id=" + download);
                    HttpURLConnection get = (HttpURLConnection) url.openConnection(java.net.Proxy.NO_PROXY);
                    get.setRequestProperty("X-FQ-Guest", timed.token);
                    try (InputStream stream = get.getInputStream()) { assertArrayEquals(contents, stream.readAllBytes()); }
                    finally { get.disconnect(); }
                } finally { response.disconnect(); }
                ac.get().guestSharingUi.showGuest();
                Dialog list = ShadowDialog.getLatestDialog();
                screenshot(list, run == 0 ? "guest-list-light" : "guest-list-dark");
                assertEquals(2, views(list.getWindow().getDecorView()).stream().filter(v -> v instanceof Button
                        && "复制链接".contentEquals(((Button) v).getText())).count());
                if (run == 1) {
                    assertTrue(timed.texts(true).isEmpty());
                    button(list, "复制链接").performClick();
                    String copied = app.getSystemService(ClipboardManager.class).getPrimaryClip().getItemAt(0).getText().toString();
                    assertEquals(sessions.active().get(0).url("127.0.0.1"), copied);
                    button(list, "结束分享").performClick();
                    assertEquals(1, sessions.active().size());
                    GuestTransfer remaining = sessions.active().get(0);
                    assertTrue(remaining.active());
                    assertTrue(timed.active() != unlimited.active());
                    assertTrue(app.getContentResolver().getPersistedUriPermissions().stream()
                            .anyMatch(permission -> permission.getUri().equals(file) && permission.isReadPermission()));
                    button(list, "查看详情").performClick();
                    button(ShadowDialog.getLatestDialog(), "结束临时传输").performClick();
                    assertTrue(GuestLink.index(app).getAll().isEmpty());
                    assertTrue(sessions.active().isEmpty());
                    assertFalse(app.getContentResolver().getPersistedUriPermissions().stream()
                            .anyMatch(permission -> permission.getUri().equals(file)));
                }
                list.dismiss();
                service.node = null;
            } finally {
                sc.destroy();
                assertTrue(service.guestCleanup.awaitTermination(5, TimeUnit.SECONDS));
            }
        }
    }
    @Test public void editorAndCountdownLightAndDark()throws Exception {
        Context context=RuntimeEnvironment.getApplication();SharedPreferences prefs=context.getSharedPreferences("settings",0);
        for(boolean dark:new boolean[]{false,true}) {
            prefs.edit().clear().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).putBoolean("dark",dark).putBoolean("dark_mode",dark).commit();
            ServiceController<ChatService> sc=Robolectric.buildService(ChatService.class).create();ChatService service=sc.get();service.networkFactory=manager->new LanNetwork(manager,Collections::emptyList);settle(service);
            Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(context,ChatService.class),service.onBind(new Intent()));
            LanNode.Listener quiet=new LanNode.Listener(){public void peersChanged(){}public void error(String message){}public void message(LanNode.Peer p,LanNode.Message m,boolean update){}};
            int port=TestPorts.chat();
            try(LanNode node=new LanNode(port,true,"guest-ui","host","测试","",quiet);ActivityController<MainActivity> ac=Robolectric.buildActivity(MainActivity.class).setup()) {
                settle(service);node.start();set(service,"node",node);MainActivity activity=ac.get();invoke(activity,"showGuest");Dialog dialog=ShadowDialog.getLatestDialog();
                EditText input=input(dialog);assertEquals("60",input.getText().toString());
                Button unitBtn=unitButton(dialog);assertEquals("分钟",unitBtn.getText().toString());
                input.setText("37");
                button(dialog, "选择文件").performClick();
                activity.onActivityResult(27, MainActivity.RESULT_CANCELED, null);
                assertTrue("取消选择应回到原面板", dialog.isShowing());
                assertEquals("37", input(dialog).getText().toString());
                android.net.Uri tree = android.provider.DocumentsContract
                        .buildTreeDocumentUri("feiq.documents", "root");
                FileFeaturesTest.provider(context);
                button(dialog, "添加文件夹").performClick();
                activity.onActivityResult(28, MainActivity.RESULT_OK, new Intent().setData(tree));
                assertSame(dialog, ShadowDialog.getLatestDialog());
                assertEquals(Collections.singletonList(tree), service.guestHost.guestFiles());
                assertEquals("37", input(dialog).getText().toString());
                assertEquals("选择文件夹不能提前保存有效期", 60, GuestTransfer.lifetimeMinutes(context));
                button(dialog, "重新选择").performClick();
                activity.onActivityResult(27, MainActivity.RESULT_OK, new Intent().setData(android.net.Uri.EMPTY));
                assertEquals(Collections.singletonList(tree), service.guestHost.guestFiles());
                button(dialog, "清空").performClick();
                assertTrue(service.guestHost.guestFiles().isEmpty());
                assertSame(dialog, ShadowDialog.getLatestDialog());
                assertEquals("37", input(dialog).getText().toString());
                input.setText("0");
                button(dialog, "保存").performClick();
                assertNotNull(input.getError());
                assertEquals(60, GuestTransfer.lifetimeMinutes(context));
                Switch receive = (Switch) views(dialog.getWindow().getDecorView()).stream()
                        .filter(v -> v instanceof Switch && "允许上传".contentEquals(((Switch) v).getText())).findFirst().orElseThrow();
                Switch allowText = (Switch) views(dialog.getWindow().getDecorView()).stream()
                        .filter(v -> v instanceof Switch && "文本互传".contentEquals(((Switch) v).getText())).findFirst().orElseThrow();
                assertFalse(receive.isChecked());assertFalse(allowText.isChecked());
                receive.setChecked(true);allowText.setChecked(true);
                assertTrue(GuestTransfer.allowUpload(context));assertTrue(GuestTransfer.allowText(context));
                input.setText("120");
                button(dialog, "保存").performClick();
                assertNull(input.getError());
                assertEquals(120, GuestTransfer.lifetimeMinutes(context));
                screenshot(dialog,"android-guest-settings-"+(dark?"dark":"light"));
                Button folderButton=button(dialog,"添加文件夹");assertTrue(folderButton.getWidth()>0);assertTrue(folderButton.getRight()<=((View)folderButton.getParent()).getWidth());
                button(dialog, "添加文件夹").performClick();
                dialog.dismiss();
                activity.onActivityResult(28, MainActivity.RESULT_OK, new Intent().setData(tree));
                assertTrue("关闭面板后不能接管迟到的文件夹", service.guestHost.guestFiles().isEmpty());
                invoke(activity,"settings");Dialog settings=ShadowDialog.getLatestDialog();button(settings,"保存").performClick();settle(service);assertEquals(120,GuestTransfer.lifetimeMinutes(context));assertTrue(GuestTransfer.allowUpload(context));assertTrue(GuestTransfer.allowText(context));if(settings.isShowing())settings.dismiss();
                invoke(activity,"showGuest");dialog=ShadowDialog.getLatestDialog();assertEquals("120",input(dialog).getText().toString());
                Switch reopenedText = (Switch) views(dialog.getWindow().getDecorView()).stream()
                        .filter(v -> v instanceof Switch && "文本互传".contentEquals(((Switch) v).getText())).findFirst().orElseThrow();
                assertTrue(reopenedText.isChecked());dialog.dismiss();
                try(GuestTransfer server=new GuestTransfer(context,Collections.emptyList(),true,true,true)) {
                    set(service,"guestTransfer",server);invoke(activity,"showGuest");dialog=ShadowDialog.getLatestDialog();screenshot(dialog,"android-guest-active-"+(dark?"dark":"light"));
                    Button receivedFiles=button(dialog,"查看已接收文件"),textTransfer=button(dialog,"文本互传");
                    LinearLayout actions=(LinearLayout)receivedFiles.getParent();float density=activity.getResources().getDisplayMetrics().density;
                    for(int width:new int[]{Math.round(284*density),Math.round(357*density)}) {
                        actions.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
                        actions.layout(0,0,width,actions.getMeasuredHeight());
                        assertTrue("两个操作按钮应保留间隔",textTransfer.getLeft()-receivedFiles.getRight()>=Math.round(8*density));
                        assertTrue("操作按钮不应铺满整行",textTransfer.getRight()<actions.getWidth());
                        for(Button action:new Button[]{receivedFiles,textTransfer}) {
                            assertTrue("操作按钮过高",action.getHeight()<=Math.round(44*density));
                            assertEquals("操作文字不应换行",1,action.getLineCount());
                            assertEquals("操作文字不能截断",0,action.getLayout().getEllipsisCount(0));
                        }
                    }
                    actions.requestLayout();
                    screenshot(dialog,"android-guest-active-compact-"+(dark?"dark":"light"));
                    button(dialog,"文本互传").performClick();Dialog textDialog=ShadowDialog.getLatestDialog();
                    EditText draft=(EditText)views(textDialog.getWindow().getDecorView()).stream().filter(v->"发送给访客的纯文本".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().orElseThrow();
                    ClipboardManager clipboard=context.getSystemService(ClipboardManager.class);ClipData oldClipboard=clipboard.getPrimaryClip();
                    try {
                        clipboard.setPrimaryClip(ClipData.newPlainText("guard","剪贴板保持原样"));draft.setText("主机 中文 English 😀\n<svg onload=alert(1)>");button(textDialog,"发布给访客").performClick();postText(server,"访客收件纯文本");
                        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));assertEquals(1,server.texts(true).size());assertEquals(1,server.texts(false).size());assertEquals("",draft.getText().toString());
                        assertEquals("剪贴板保持原样",clipboard.getPrimaryClip().getItemAt(0).getText().toString());
                        assertTrue(views(textDialog.getWindow().getDecorView()).stream().anyMatch(v->v instanceof TextView&&"访客收件纯文本".contentEquals(((TextView)v).getText())));
                        View visitorCopy=views(textDialog.getWindow().getDecorView()).stream().filter(v->v instanceof Button&&"复制访客文本".contentEquals(v.getContentDescription()==null?"":v.getContentDescription())).findFirst().orElseThrow();
                        visitorCopy.performClick();assertEquals("访客收件纯文本",clipboard.getPrimaryClip().getItemAt(0).getText().toString());
                        screenshot(textDialog,"android-guest-text-"+(dark?"dark":"light"));
                        List<View> textViews=views(textDialog.getWindow().getDecorView());
                        TextView visitorText=(TextView)textViews.stream().filter(v->v instanceof TextView&&!(v instanceof Button)&&"访客收件纯文本".contentEquals(((TextView)v).getText())).findFirst().orElseThrow();
                        TextView hostText=(TextView)textViews.stream().filter(v->v instanceof TextView&&!(v instanceof EditText)&&((TextView)v).getText().toString().startsWith("主机 中文")).findFirst().orElseThrow();
                        assertEquals("短文本不应被气泡挤成多行",1,visitorText.getLineCount());
                        for(TextView content:new TextView[]{visitorText,hostText})assertTrue("气泡正文不能被截断",content.getHeight()>=content.getLayout().getHeight());
                        View visitorBubble=(View)visitorText.getParent(),hostBubble=(View)hostText.getParent();int[] left=new int[2],right=new int[2];
                        visitorBubble.getLocationInWindow(left);hostBubble.getLocationInWindow(right);
                        assertTrue("访客文本靠左、本机发布靠右",left[0]<right[0]&&left[0]+visitorBubble.getWidth()<right[0]+hostBubble.getWidth());
                        draft.setText("结束要清空的草稿");
                        service.stopGuest();Shadows.shadowOf(Looper.getMainLooper()).idle();assertFalse(textDialog.isShowing());assertEquals("",draft.getText().toString());assertTrue(server.texts(true).isEmpty());assertTrue(server.texts(false).isEmpty());
                        button(textDialog,"发布给访客").performClick();assertTrue("迟到点击不能发布",server.texts(true).isEmpty());
                    } finally {if(oldClipboard!=null)clipboard.setPrimaryClip(oldClipboard);else clipboard.clearPrimaryClip();}
                    GuestTransfer countdownServer=new GuestTransfer(context,Collections.emptyList(),true,true,true);set(service,"guestTransfer",countdownServer);invoke(activity,"showGuest");dialog=ShadowDialog.getLatestDialog();
                    try {
                    set(countdownServer,"deadline",System.nanoTime()+TimeUnit.MINUTES.toNanos(2));Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
                    StringBuilder captions=new StringBuilder();for(View view:views(dialog.getWindow().getDecorView()))if(view instanceof TextView)captions.append(((TextView)view).getText()).append('|');
                    assertTrue("remaining="+countdownServer.remainingMinutes()+" showing="+dialog.isShowing()+" captions="+captions,captions.toString().contains("剩余约 2 分钟"));
                    set(countdownServer,"deadline",System.nanoTime()-1);Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));assertFalse("到期仍显示可用链接",dialog.isShowing());
                    assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("已结束"));service.stopGuest();assertNull(service.guestTransfer());
                    } finally {countdownServer.close();}
                }
            }finally{sc.destroy();}
        }
    }
}
