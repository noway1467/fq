package org.feiqlight.android;

import android.app.Dialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Rect;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.feiqlight.android.core.LanNode;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w393dp-h852dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class NightModeMenuTest {
    private static void settle(ChatService service) throws Exception {
        for (int i = 0; i < 8; i++) {
            service.io.submit(() -> { }).get(5, TimeUnit.SECONDS);
            service.archive.submit(() -> { }).get(5, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
        }
    }

    private static ViewGroup modes(Dialog menu) {
        return menu.getWindow().getDecorView().findViewWithTag("menu-night-mode");
    }

    private static View mode(Dialog menu, String label) {
        ViewGroup row = (ViewGroup) modes(menu).getChildAt(1);
        for (int i = 0; i < row.getChildCount(); i++) {
            View item = row.getChildAt(i);
            if (label.equals(item.getContentDescription())) return item;
        }
        throw new AssertionError("缺少主题按钮 " + label);
    }

    private static void snapshot(Dialog menu, String name, int width, int height) throws Exception {
        View decor = menu.getWindow().getDecorView();
        decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, width, height);
        ViewGroup night = modes(menu);
        ScrollView scroll = (ScrollView) night.getParent().getParent();
        scroll.scrollTo(0, Math.max(0, night.getBottom() - scroll.getHeight()));
        assertTrue(((TextView) night.getChildAt(0)).getCompoundDrawables()[0] instanceof MenuIcon);
        int selected = 0;
        ViewGroup group = (ViewGroup) night.getChildAt(1);
        assertTrue(group.getLeft() >= night.getChildAt(0).getRight());
        assertTrue(group.getRight() <= night.getWidth());
        assertNull(group.getBackground());
        assertEquals(3, group.getChildCount());
        for (int i = 0; i < group.getChildCount(); i++) {
            View button = group.getChildAt(i);
            assertTrue(button instanceof IconButton);
            assertTrue(button.getWidth() >= 48 * decor.getResources().getDisplayMetrics().density);
            assertTrue(button.getRight() <= group.getWidth());
            if (i > 0) assertTrue(button.getLeft() >= group.getChildAt(i - 1).getRight());
            if (button.isSelected()) selected++;
        }
        assertEquals(1, selected);
        UiTestSupport.snapshotView(night, name + "-row");
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        decor.draw(new Canvas(bitmap));
        File directory = new File(System.getProperty("feiq.previewDir"));
        assertTrue(directory.isDirectory() || directory.mkdirs());
        try (FileOutputStream output = new FileOutputStream(new File(directory, name + ".png"))) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output));
        } finally {
            bitmap.recycle();
        }
    }

    private static void bind(ChatService service) {
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(service, ChatService.class), service.onBind(new Intent()));
    }

    @Test public void menuChangesThemeImmediatelyAndKeepsChoiceAfterRecreation() throws Exception {
        SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).putBoolean("connection_enabled", false)
                .putBoolean("follow_system_theme", true).putString("accent", "purple").commit();
        ServiceController<ChatService> serviceController = Robolectric.buildService(ChatService.class).create();
        ChatService service = serviceController.get();
        try {
            bind(service);
            try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity = controller.get();
                settle(service);
                long epoch = service.connectionEpoch();
                Dialog menu = activity.navigationMenusUi.showMenu(activity.ownAvatar);
                assertTrue(mode(menu, "自动（跟随系统）").isSelected());
                snapshot(menu, "night-menu-light", 786, 1704);
                View decor = menu.getWindow().getDecorView();
                View originalToggle = mode(menu, "夜间");
                originalToggle.performClick();
                assertTrue("主题切换关闭了侧栏并重新播放进场动画", menu.isShowing());
                assertSame(menu, ShadowDialog.getLatestDialog());
                assertSame(decor, menu.getWindow().getDecorView());
                assertSame(originalToggle, mode(menu, "夜间"));
                assertTrue(activity.isDarkTheme());
                assertTrue(originalToggle.isSelected());
                assertFalse(prefs.getBoolean("follow_system_theme", true));
                assertEquals("purple", prefs.getString("accent", ""));
                assertEquals(epoch, service.connectionEpoch());
                snapshot(menu, "night-menu-dark", 786, 1704);
                TextView title = (TextView) modes(menu).getChildAt(0);
                title.setText("主题模式 · Theme mode");
                title.setTextSize(20);
                snapshot(menu, "night-menu-compact", 640, 1280);
                menu.dismiss();
            }
            try (ActivityController<MainActivity> reopened = Robolectric.buildActivity(MainActivity.class).setup()) {
                settle(service);
                assertTrue(reopened.get().isDarkTheme());
                Dialog menu = reopened.get().navigationMenusUi.showMenu(reopened.get().ownAvatar);
                assertTrue(mode(menu, "夜间").isSelected());
                mode(menu, "日间").performClick();
                assertFalse(reopened.get().isDarkTheme());
                assertTrue(mode(menu, "日间").isSelected());
                assertFalse(prefs.getBoolean("dark_mode", true));
                View automatic = mode(menu, "自动（跟随系统）");
                automatic.setHovered(true);
                snapshot(menu, "night-menu-day-hover", 786, 1704);
                assertTrue(mode(menu, "日间").isSelected());
                automatic.setHovered(false);
                mode(menu, "自动（跟随系统）").performClick();
                assertTrue(prefs.getBoolean("follow_system_theme", false));
                assertTrue(mode(menu, "自动（跟随系统）").isSelected());
                assertEquals(reopened.get().systemDark(), reopened.get().isDarkTheme());
                ShadowDialog.getLatestDialog().dismiss();
            }
        } finally {
            serviceController.destroy();
            assertTrue(service.io.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test @Config(qualifiers = "w320dp-h550dp-xhdpi")
    public void repeatedThemeChangesKeepMenuBoundsInsetsFocusAndScroll() throws Exception {
        SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> serviceController = Robolectric.buildService(ChatService.class).create();
        try {
            bind(serviceController.get());
            try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity = controller.get();
                settle(serviceController.get());
                Dialog menu = activity.navigationMenusUi.showMenu(activity.ownAvatar);
                View decor = menu.getWindow().getDecorView();
                View page = decor.findViewWithTag("main-menu-page");
                View night = mode(menu, "夜间");
                ViewGroup options = (ViewGroup) modes(menu).getParent();
                ScrollView scroll = (ScrollView) options.getParent();
                WindowInsets insets = new WindowInsets.Builder()
                        .setInsets(WindowInsets.Type.systemBars(), Insets.of(0, 48, 0, 48)).build();
                page.dispatchApplyWindowInsets(insets);
                assertEquals(48, page.getPaddingTop());
                assertEquals(48, page.getPaddingBottom());
                // 宿主窗口会再次派发自己的 Insets；先稳定真实窗口基线，再比较主题切换前后。
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
                int topInset = page.getPaddingTop();
                int bottomInset = page.getPaddingBottom();
                System.out.println("MENU_INSETS before_theme=" + topInset + "," + bottomInset);
                int enterAnimation = menu.getWindow().getAttributes().windowAnimations;
                assertEquals(R.style.SidePageAnimation, enterAnimation);
                {
                    int width = activity.getResources().getDisplayMetrics().widthPixels;
                    int height = activity.getResources().getDisplayMetrics().heightPixels;
                    decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                    decor.layout(0, 0, width, height);
                    night.setFocusableInTouchMode(true);
                    assertTrue("夹具必须先获得按钮焦点", night.requestFocus());
                    scroll.scrollTo(0, activity.dp(100));
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
                    assertTrue("基线按钮未持有焦点", night.hasFocus());
                    int position = scroll.getScrollY();
                    assertTrue("夹具必须覆盖已滚动侧栏", position > 0);
                    Rect[] bounds = new Rect[options.getChildCount()];
                    View[] children = new View[bounds.length];
                    for (int i = 0; i < children.length; i++) {
                        children[i] = options.getChildAt(i);
                        bounds[i] = new Rect();
                        children[i].getHitRect(bounds[i]);
                    }
                    for (int change = 0; change < 8; change++) {
                        mode(menu, change % 2 == 0 ? "夜间" : "日间").performClick();
                        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
                        assertTrue("连续切换关闭了原侧栏窗口", menu.isShowing());
                        assertSame(menu, ShadowDialog.getLatestDialog());
                        assertSame(night, mode(menu, "夜间"));
                        decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                        decor.layout(0, 0, width, height);
                        assertEquals(WindowManager.LayoutParams.MATCH_PARENT, menu.getWindow().getAttributes().width);
                        assertEquals(WindowManager.LayoutParams.MATCH_PARENT, menu.getWindow().getAttributes().height);
                        assertEquals(enterAnimation, menu.getWindow().getAttributes().windowAnimations);
                        assertEquals(topInset, page.getPaddingTop());
                        assertEquals(bottomInset, page.getPaddingBottom());
                        assertEquals(position, scroll.getScrollY());
                        assertTrue(night.hasFocus());
                        assertEquals(children.length, options.getChildCount());
                        for (int i = 0; i < children.length; i++) {
                            assertSame(children[i], options.getChildAt(i));
                            Rect current = new Rect();
                            children[i].getHitRect(current);
                            assertEquals("切主题改变侧栏条目尺寸或位置", bounds[i], current);
                        }
                    }
                }
                menu.dismiss();
            }
        } finally {
            serviceController.destroy();
            assertTrue(serviceController.get().io.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void themeChangeKeepsOldHistoryDraftSelectionAndMessageSelection() throws Exception {
        SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> serviceController = Robolectric.buildService(ChatService.class).create();
        ChatService service = serviceController.get();
        try {
            settle(service);
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:24250"), "history", "host", "历史", "");
            service.io.submit(() -> {
                for (int i = 1; i <= 180; i++) {
                    LanNode.Message message = new LanNode.Message();
                    message.number = i;
                    message.time = i * 1000L;
                    message.text = "中文 English 这是较早的聊天记录 " + i;
                    message.state = "已收到";
                    service.store.message(peer, message, false, true);
                }
                service.publish();
            }).get(5, TimeUnit.SECONDS);
            bind(service);
            try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity = controller.get();
                settle(service);
                activity.open(peer.id());
                settle(service);
                LanNode.Message anchor = service.store.findMessage(peer.id(), 15, false);
                activity.archiveAnchor = anchor;
                activity.historySignature = "";
                activity.changed();
                settle(service);
                assertTrue(activity.messageRows.stream().anyMatch(message -> message.number == 15));
                activity.editor.setText("保留草稿 English，长文本".repeat(20));
                activity.editor.setSelection(3, 8);
                activity.selectingMessages = true;
                activity.messageMarks.add(MainActivity.messageKey(anchor));
                Dialog menu = activity.navigationMenusUi.showMenu(activity.toolbar);
                mode(menu, "夜间").performClick();
                settle(service);
                assertSame("切换主题丢失了旧页定位", anchor, activity.archiveAnchor);
                assertTrue(activity.messageRows.stream().anyMatch(message -> message.number == 15));
                assertTrue(activity.editor.getText().toString().startsWith("保留草稿 English"));
                assertEquals(3, activity.editor.getSelectionStart());
                assertEquals(8, activity.editor.getSelectionEnd());
                assertTrue(activity.selectingMessages);
                assertTrue(activity.messageMarks.contains(MainActivity.messageKey(anchor)));
                assertEquals(View.VISIBLE, activity.returnToLatest.getVisibility());
                ShadowDialog.getLatestDialog().dismiss();
            }
        } finally {
            serviceController.destroy();
            assertTrue(service.io.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test @Config(shadows = CollaborationTest.FailingCommitEditor.class)
    public void failedThemeWriteRestoresAbsentKeysAndDoesNotApplyTheme() throws Exception {
        SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).putString("unrelated", "保留").commit();
        ServiceController<ChatService> serviceController = Robolectric.buildService(ChatService.class).create();
        try {
            bind(serviceController.get());
            try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
                settle(serviceController.get());
                MainActivity activity = controller.get();
                Dialog menu = activity.navigationMenusUi.showMenu(activity.ownAvatar);
                CollaborationTest.FailingCommitEditor.failures = 2;
                mode(menu, "夜间").performClick();
                assertTrue(menu.isShowing());
                assertTrue(mode(menu, "日间").isSelected());
                assertFalse(activity.isDarkTheme());
                assertFalse(prefs.contains("dark_mode"));
                assertFalse(prefs.contains("follow_system_theme"));
                assertEquals("保留", prefs.getString("unrelated", ""));
                menu.dismiss();
            }
        } finally {
            CollaborationTest.FailingCommitEditor.failures = 0;
            serviceController.destroy();
        }
    }
}
