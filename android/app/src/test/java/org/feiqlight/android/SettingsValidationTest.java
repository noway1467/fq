package org.feiqlight.android;

import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public final class SettingsValidationTest {
    @Test @Config(shadows=CollaborationTest.FailingCommitEditor.class)
    public void receiveDirectoryWriteFailureKeepsPreviousChoiceAndVisibleLabel() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences("settings", 0);
        Uri previous = Uri.parse("content://audit-documents/tree/old");
        Uri selected = Uri.parse("content://audit-documents/tree/new");
        assertTrue(prefs.edit().clear().putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false).putString(ReceivedStorage.TREE, previous.toString())
                .putString("unrelated", "保留").commit());
        ServiceController<ChatService> service = Robolectric.buildService(ChatService.class).create();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(context, ChatService.class), service.get().onBind(new Intent()));
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            activity.settingsUi.settings(2);
            Dialog dialog = ShadowDialog.getLatestDialog();
            Button reset = (Button)views(dialog.getWindow().getDecorView()).stream()
                    .filter(view -> view instanceof Button && "恢复默认目录".contentEquals(((Button)view).getText()))
                    .findFirst().orElseThrow();
            String label = activity.folderLabel.getText().toString();
            CollaborationTest.FailingCommitEditor.failures = 1;
            reset.performClick();
            assertEquals(previous, activity.receivedStorage.tree());
            assertEquals(label, activity.folderLabel.getText().toString());
            assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("保存失败"));
            CollaborationTest.FailingCommitEditor.failures = 0;
            reset.performClick();
            assertNull(activity.receivedStorage.tree());
            assertFalse(prefs.contains(ReceivedStorage.TREE));
            assertEquals(ReceivedStorage.DEFAULT_FOLDER, activity.folderLabel.getText().toString());
            CollaborationTest.FailingCommitEditor.failures = 2;
            assertThrows(java.io.IOException.class, () -> activity.receivedStorage.setTree(selected));
            assertFalse("失败应保留原键缺失状态", prefs.contains(ReceivedStorage.TREE));
            assertEquals("保留", prefs.getString("unrelated", ""));
            CollaborationTest.FailingCommitEditor.failures = 0;
            activity.receivedStorage.setTree(selected);
            assertEquals(selected, new ReceivedStorage(context).tree());
            dialog.dismiss();
        } finally {
            CollaborationTest.FailingCommitEditor.failures = 0;
            service.destroy();
        }
    }

    @Test public void backgroundImageSwapUpdatesWallpaperOwnerWithoutOverlayingScroll() throws Exception {
        android.app.Application app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = app.getSharedPreferences("settings", 0);
        String unused = "content://review128/document/missing-wallpaper";
        prefs.edit().clear().putBoolean("auto_connect", false).putString("chat_background", "orbits")
                .putString("background_image", unused).commit();
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        ActivityController<MainActivity> activity = null;
        int port = TestPorts.chat();
        try {
            ConnectionRestoreTest.settle(service);
            service.connectionFactory = (settings, listener) -> new org.feiqlight.android.core.LanNode(
                    port, true, "wallpaper-owner", "host", "背景验证", "", listener);
            service.onStartCommand(new Intent(), 0, 1);
            ConnectionRestoreTest.settle(service);
            org.feiqlight.android.core.LanNode.Peer peer = new org.feiqlight.android.core.LanNode.Peer(
                    org.feiqlight.android.core.LanNode.endpoint("127.0.0.1:24250"), "wallpaper-peer", "host", "背景", "");
            org.feiqlight.android.core.LanNode.Message message = new org.feiqlight.android.core.LanNode.Message();
            message.number = 1;
            message.text = "中文 English";
            message.time = System.currentTimeMillis();
            service.io.submit(() -> service.store.message(peer, message, false, false))
                    .get(5, java.util.concurrent.TimeUnit.SECONDS);
            ConnectionRestoreTest.settle(service);
            shadowOf(app).setComponentNameAndServiceForBindService(
                    new ComponentName(service, ChatService.class), service.onBind(new Intent()));
            activity = Robolectric.buildActivity(MainActivity.class).setup();
            activity.get().open(peer.id());
            ConnectionRestoreTest.settle(service);
            MainActivity page = activity.get();
            assertEquals(unused, prefs.getString("background_image", ""));
            assertNotEquals("背景图片不可用，已使用内置背景", org.robolectric.shadows.ShadowToast.getTextOfLatestToast());
            assertEquals("", UiTestSupport.field(page, "loadedBackground"));
            View root = page.root;
            View messages = page.messages;
            android.graphics.drawable.Drawable previous = page.body.getBackground();
            for (int color : new int[]{Color.GREEN, Color.CYAN}) {
                File image = new File(app.getCacheDir(), "wallpaper-" + color + ".png");
                Bitmap bitmap = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888);
                try (FileOutputStream output = new FileOutputStream(image)) {
                    bitmap.eraseColor(color);
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output));
                } finally {
                    bitmap.recycle();
                }
                page.settingsUi.settings();
                Dialog dialog = ShadowDialog.getLatestDialog();
                View decor = dialog.getWindow().getDecorView();
                decor.findViewWithTag("settings-tab:1").performClick();
                ((AppearanceSettingsUi.State) page.wallpaperChoices.getTag()).pendingBackgroundImage =
                        Uri.fromFile(image).toString();
                decor.findViewWithTag("image").performClick();
                Button save = (Button) views(decor).stream()
                        .filter(view -> view instanceof Button && "保存".contentEquals(((Button) view).getText()))
                        .findFirst().orElseThrow();
                save.performClick();
                assertFalse(dialog.isShowing());
                assertNotSame("背景所属容器没有更新", previous, page.body.getBackground());
                assertNull("透明滚动层不应叠加另一份背景", page.scroll.getBackground());
                assertSame(root, page.root);
                assertSame(messages, page.messages);
                assertTrue(service.online());
                previous = page.body.getBackground();
            }
        } finally {
            if (activity != null) activity.pause().stop().destroy();
            controller.destroy();
            assertTrue(service.io.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test public void defaultDirectoryChoiceDiscardsEarlierValidationResult() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", 0).edit().putBoolean("auto_connect", false)
                .putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> service = Robolectric.buildService(ChatService.class).create();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(context, ChatService.class), service.get().onBind(new Intent()));
        java.util.concurrent.CountDownLatch validating = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            ConnectionRestoreTest.settle(service.get());
            activity.settingsUi.settings(2);
            Dialog dialog = ShadowDialog.getLatestDialog();
            long request = ++activity.folderRequest;
            activity.readFile(() -> {
                validating.countDown();
                if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("未释放目录校验");
                return Uri.parse("content://audit-documents/tree/earlier");
            }, () -> request == activity.folderRequest, activity.receivedDirectoryUi::select);
            assertTrue(validating.await(5, java.util.concurrent.TimeUnit.SECONDS));
            Button reset = (Button)views(dialog.getWindow().getDecorView()).stream()
                    .filter(view -> view instanceof Button && "恢复默认目录".contentEquals(((Button)view).getText()))
                    .findFirst().orElseThrow();
            reset.performClick();
            release.countDown();
            java.lang.reflect.Field worker = MainActivity.class.getDeclaredField("fileQueries");
            worker.setAccessible(true);
            ((java.util.concurrent.ExecutorService)worker.get(activity)).submit(() -> {}).get(5,
                    java.util.concurrent.TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
            assertNull(activity.receivedStorage.tree());
            assertEquals(ReceivedStorage.DEFAULT_FOLDER, activity.folderLabel.getText().toString());
            dialog.dismiss();
        } finally {
            release.countDown();
            service.destroy();
        }
    }

    @Test public void searchUpdatesEmptyStateWithoutWaitingForConnectionRefresh() {
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", 0).edit().clear()
                .putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> service = Robolectric.buildService(ChatService.class).create();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(context, ChatService.class), service.get().onBind(new Intent()));
        try (ActivityController<MainActivity> activity = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity page = activity.get();
            assertEquals("暂无会话", page.empty.getText().toString());
            page.search.setText("不存在的 English empty");
            assertEquals("没有结果", page.empty.getText().toString());
            page.search.setText("");
            assertEquals("暂无会话", page.empty.getText().toString());
        } finally {
            service.destroy();
        }
    }

    @Test public void backgroundOnlySaveKeepsConnectionLocksAndPage() throws Exception {
        android.app.Application app = RuntimeEnvironment.getApplication();
        app.getSharedPreferences("settings", 0).edit().clear()
                .putBoolean("auto_connect", false).putString("chat_background", "orbits").commit();
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        ActivityController<MainActivity> activity = null;
        Dialog dialog = null;
        int port = TestPorts.chat();
        try {
            ConnectionRestoreTest.settle(service);
            service.connectionFactory = (prefs, listener) -> new org.feiqlight.android.core.LanNode(
                    port, true, "settings-background", "host", "设置测试", "", listener);
            service.onStartCommand(new Intent(), 0, 1);
            ConnectionRestoreTest.settle(service);
            android.os.PowerManager.WakeLock lock = service.cpuLock;
            assertNotNull(lock);
            shadowOf(app).setComponentNameAndServiceForBindService(
                    new ComponentName(service, ChatService.class), service.onBind(new Intent()));
            activity = Robolectric.buildActivity(MainActivity.class).setup();
            ConnectionRestoreTest.settle(service);
            View originalPage = activity.get().root;
            activity.get().settingsUi.settings();
            dialog = ShadowDialog.getLatestDialog();
            View decor = dialog.getWindow().getDecorView();
            decor.findViewWithTag("settings-tab:1").performClick();
            decor.findViewWithTag("none").performClick();
            Button save = (Button) views(decor).stream()
                    .filter(view -> view instanceof Button && "保存".contentEquals(((Button) view).getText()))
                    .findFirst().orElseThrow();
            save.performClick();
            assertFalse(dialog.isShowing());
            assertSame("只换背景重新释放申请了连接锁", lock, service.cpuLock);
            assertTrue(lock.isHeld());
            assertSame("只换背景重建了整个页面", originalPage, activity.get().root);
            assertTrue(service.online());
        } finally {
            if (dialog != null && dialog.isShowing()) dialog.dismiss();
            if (activity != null) activity.pause().stop().destroy();
            controller.destroy();
            assertTrue(service.io.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    @Test @Config(shadows=CollaborationTest.FailingCommitEditor.class)
    public void failedSaveRestoresAutomaticSwitchesAndUntouchedSettings()throws Exception {
        Context context=RuntimeEnvironment.getApplication();SharedPreferences prefs=context.getSharedPreferences("settings",0);
        prefs.edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).putBoolean(ReceivedStorage.AUTO,false).putBoolean(ReceivedStorage.AUTO_RETRY,false).putString("name","旧昵称").putString("unrelated","保留").commit();
        ServiceController<ChatService> service=Robolectric.buildService(ChatService.class).create();shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(context,ChatService.class),service.get().onBind(new Intent()));
        try(ActivityController<MainActivity> activity=Robolectric.buildActivity(MainActivity.class).setup()){
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity.get());Dialog dialog=ShadowDialog.getLatestDialog();View decor=dialog.getWindow().getDecorView();decor.findViewWithTag("settings-tab:2").performClick();
            for(View view:views(decor))if(view instanceof android.widget.Switch&&("自动接收文件".contentEquals(view.getContentDescription())||"自动重试收发".contentEquals(view.getContentDescription())))((android.widget.Switch)view).setChecked(true);
            decor.findViewWithTag("settings-tab:1").performClick();
            ((AppearanceSettingsUi.State) activity.get().wallpaperChoices.getTag()).pendingBackgroundImage =
                    "content://review128/document/new-wallpaper";
            decor.findViewWithTag("image").performClick();
            Button save=(Button)views(decor).stream().filter(view->view instanceof Button&&"保存".contentEquals(((Button)view).getText())).findFirst().orElseThrow();
            CollaborationTest.FailingCommitEditor.failures=2;save.performClick();assertTrue(dialog.isShowing());assertFalse(new ReceivedStorage(context).automatic());assertFalse(new ReceivedStorage(context).autoRetry());assertEquals("保留",prefs.getString("unrelated",""));assertEquals("旧昵称",prefs.getString("name",""));
            assertFalse("失败回滚没有恢复图片键的原缺失状态", prefs.contains("background_image"));
            assertNotEquals("image", prefs.getString("chat_background", "orbits"));
            CollaborationTest.FailingCommitEditor.failures=0;save.performClick();assertFalse(dialog.isShowing());assertTrue(new ReceivedStorage(context).automatic());assertTrue(new ReceivedStorage(context).autoRetry());
            assertEquals("content://review128/document/new-wallpaper", prefs.getString("background_image", ""));
            assertEquals("image", prefs.getString("chat_background", ""));
        }finally{CollaborationTest.FailingCommitEditor.failures=0;service.destroy();}
    }
    @Test public void invalidConcurrencySelectsItsOwnPageAndKeepsOtherFieldsClear() throws Exception {
        Context context=RuntimeEnvironment.getApplication();
        SharedPreferences prefs=context.getSharedPreferences("settings",0);
        prefs.edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).putBoolean("follow_system_theme",false).commit();
        for(boolean dark:new boolean[]{false,true}) {
            prefs.edit().putBoolean("dark_mode",dark).commit();
            ServiceController<ChatService> service=Robolectric.buildService(ChatService.class).create();
            shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(context,ChatService.class),service.get().onBind(new Intent()));
            ActivityController<MainActivity> activity=Robolectric.buildActivity(MainActivity.class).setup();
            Dialog dialog=null;
            try {
                Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity.get());
                dialog=ShadowDialog.getLatestDialog();View decor=dialog.getWindow().getDecorView();
                decor.findViewWithTag("settings-tab:2").performClick();
                EditText limit=(EditText)views(decor).stream().filter(view->"同时接收文件数（1–6）".contentEquals(view.getContentDescription()==null?"":view.getContentDescription())).findFirst().orElseThrow();
                Button save=(Button)views(decor).stream().filter(view->view instanceof Button&&"保存".contentEquals(((Button)view).getText())).findFirst().orElseThrow();
                for(String invalid:new String[]{"0","7","abc"}) {
                    decor.findViewWithTag("settings-tab:0").performClick();limit.setText(invalid);save.performClick();shadowOf(Looper.getMainLooper()).idle();
                    assertTrue(dialog.isShowing());assertEquals(View.VISIBLE,decor.findViewWithTag("settings-page:2").getVisibility());
                    assertEquals(View.GONE,decor.findViewWithTag("settings-page:0").getVisibility());
                    assertTrue(decor.findViewWithTag("settings-tab:2").isSelected());assertTrue(limit.isShown());assertTrue(limit.hasFocus());
                    assertEquals("同时接收文件数须为 1–6 的整数",limit.getError().toString());
                    for(View view:views(decor.findViewWithTag("settings-page:0")))if(view instanceof EditText)assertNull(((EditText)view).getError());
                    assertEquals(3,prefs.getInt("concurrent_receive_limit",3));
                }
                limit.setText("6");
                EditText speed = (EditText) views(decor).stream().filter(view ->
                        "下载总限速（0 不限速）".equals(view.getContentDescription())).findFirst().orElseThrow();
                assertEquals("0", speed.getText().toString());
                speed.setText("1048577");
                save.performClick();
                assertTrue(dialog.isShowing());
                assertEquals(0, ServiceConnectionHost.downloadLimit(prefs));
                Button unit = (Button) views(decor).stream().filter(view ->
                        "下载限速单位".equals(view.getContentDescription())).findFirst().orElseThrow();
                assertEquals("KB/s", unit.getText().toString());
                unit.performClick();
                var menu = org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu();
                assertTrue(menu.getMenu().performIdentifierAction(1024, 0));
                assertEquals("MB/s", unit.getText().toString());
                speed.setText("1025");
                save.performClick();
                assertTrue(dialog.isShowing());
                assertEquals(0, ServiceConnectionHost.downloadLimit(prefs));
                speed.setText("2");
                save.performClick();
                assertFalse(dialog.isShowing());
                assertEquals(6, prefs.getInt("concurrent_receive_limit", 3));
                assertEquals(2048, ServiceConnectionHost.downloadLimit(prefs));
                settings.invoke(activity.get());
                dialog = ShadowDialog.getLatestDialog();
                decor = dialog.getWindow().getDecorView();
                decor.findViewWithTag("settings-tab:2").performClick();
                assertTrue(views(decor).stream().anyMatch(view -> view instanceof Button
                        && "MB/s".contentEquals(((Button)view).getText())));
                assertTrue(views(decor).stream().anyMatch(view -> view instanceof EditText
                        && "下载总限速（0 不限速）".equals(view.getContentDescription())
                        && "2".contentEquals(((EditText)view).getText())));
                prefs.edit().putInt("concurrent_receive_limit", 3).remove("download_limit_kib").commit();
            } finally {
                if(dialog!=null&&dialog.isShowing())dialog.dismiss();activity.destroy();service.destroy();
            }
        }
    }
    private static List<View> views(View root) {
        List<View> result=new ArrayList<>();result.add(root);
        if(root instanceof ViewGroup)for(int index=0;index<((ViewGroup)root).getChildCount();index++)result.addAll(views(((ViewGroup)root).getChildAt(index)));
        return result;
    }

    @Test public void portWithSurroundingSpacesSavesAsNumber() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = context.getSharedPreferences("settings", 0);
        prefs.edit().putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> service = Robolectric.buildService(ChatService.class).create();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(context, ChatService.class), service.get().onBind(new Intent()));
        try (ActivityController<MainActivity> activity = Robolectric.buildActivity(MainActivity.class).setup()) {
            activity.get().settingsUi.settings();
            Dialog dialog = ShadowDialog.getLatestDialog();
            View decor = dialog.getWindow().getDecorView();
            EditText port = (EditText) views(decor).stream()
                    .filter(view -> view instanceof EditText && "端口".contentEquals(view.getContentDescription()))
                    .findFirst().orElseThrow();
            port.setText(" 2426 ");
            ((Button) views(decor).stream().filter(view -> view instanceof Button
                    && "保存".contentEquals(((Button) view).getText())).findFirst().orElseThrow()).performClick();
            assertFalse(dialog.isShowing());
            assertEquals(2426, prefs.getInt("port", 0));
        } finally {
            service.destroy();
        }
    }
}
