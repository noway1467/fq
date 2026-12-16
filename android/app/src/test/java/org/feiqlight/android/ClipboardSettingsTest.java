package org.feiqlight.android;

import android.Manifest;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.Switch;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;
import static org.junit.Assert.*;

@RunWith(org.robolectric.RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w393dp-h750dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ClipboardSettingsTest {
    @org.robolectric.annotation.Implements(android.app.Activity.class)
    public static class RestrictedAssistActivity extends org.robolectric.shadows.ShadowActivity {
        @org.robolectric.annotation.Implementation
        protected void startActivity(Intent intent) {
            if ("android.settings.ACCESSIBILITY_DETAILS_SETTINGS".equals(intent.getAction())) {
                throw new SecurityException("OPEN_ACCESSIBILITY_DETAILS_SETTINGS");
            }
            RuntimeEnvironment.getApplication().startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
    }
    private static List<View> views(View view) {
        List<View> result = new ArrayList<>();
        result.add(view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) result.addAll(views(group.getChildAt(i)));
        }
        return result;
    }

    private static Rect bounds(View child, ViewGroup root) {
        Rect result = new Rect(0, 0, child.getWidth(), child.getHeight());
        root.offsetDescendantRectToMyCoords(child, result);
        return result;
    }

    @Test public void permissionResultAndRegularSettingsPreserveScreenshotChoice() throws Exception {
        SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(service, ChatService.class), service.onBind(new Intent()));
        try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = ac.get();
            activity.service = service;
            Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
            activity.onRequestPermissionsResult(ScreenshotSync.REQUEST, new String[0], new int[0]);
            assertFalse(service.screenshotSync.enabled());
            assertTrue(org.robolectric.shadows.ShadowToast.getTextOfLatestToast().contains("所有照片"));
            Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES);
            activity.onRequestPermissionsResult(ScreenshotSync.REQUEST, new String[0], new int[0]);
            assertTrue(service.screenshotSync.enabled());
            final boolean[] confirmation = {false};
            activity.clipboardSettingsUi.confirmSync("工作室电脑", selected -> {
                confirmation[0] = true;
                activity.clipboardSettingsUi.applyScreenshotChoice(selected);
            });
            Dialog confirm = ShadowDialog.getLatestDialog();
            Switch screenshotChoice = (Switch) views(confirm.getWindow().getDecorView()).stream()
                    .filter(view -> view instanceof Switch).findFirst().get();
            assertTrue(screenshotChoice.isChecked());
            screenshotChoice.setChecked(false);
            for (View view : views(confirm.getWindow().getDecorView())) {
                if (view instanceof Button && "确认信任".contentEquals(((Button) view).getText())) view.performClick();
            }
            assertTrue(confirmation[0]);
            assertFalse(service.screenshotSync.enabled());
            activity.clipboardSettingsUi.applyScreenshotChoice(true);
            activity.settingsUi.settings();
            Dialog settings = ShadowDialog.getLatestDialog();
            for (View view : views(settings.getWindow().getDecorView())) {
                if (view instanceof Button && "保存".contentEquals(((Button) view).getText())) view.performClick();
            }
            assertTrue(service.screenshotSync.enabled());
            if (settings.isShowing()) settings.dismiss();
        } finally {
            sc.destroy();
        }
    }

    @Test public void screenshotPanelLightDarkNarrowAndLargeTextKeepsActionGaps() throws Exception {
        SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(service, ChatService.class), service.onBind(new Intent()));
        try {
            for (boolean dark : new boolean[]{false, true}) {
                prefs.edit().putBoolean("dark_mode", dark).putBoolean("follow_system_theme", false).commit();
                try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).setup()) {
                    MainActivity activity = ac.get();
                    activity.service = service;
                    for (boolean large : new boolean[]{false, true}) {
                        service.clipboardSync.reportStatus(large
                                ? "中文 English 长设备名称：剪贴板已暂存 1 分钟，对方上线后自动同步" : "尚无同步记录");
                        activity.clipboardSettingsUi.show();
                        Dialog dialog = ShadowDialog.getLatestDialog();
                        ViewGroup root = (ViewGroup) dialog.getWindow().getDecorView();
                        List<Button> buttons = new ArrayList<>();
                        for (View view : views(root)) {
                            if (large && view instanceof TextView) {
                                TextView text = (TextView) view;
                                text.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, text.getTextSize() * 1.3f);
                            }
                            if (view instanceof Button && !(view instanceof Switch)
                                    && ((Button) view).length() > 0) buttons.add((Button) view);
                        }
                        int width = activity.dp(large ? 320 : 393);
                        root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                                View.MeasureSpec.makeMeasureSpec(activity.dp(750), View.MeasureSpec.AT_MOST));
                        root.layout(0, 0, width, root.getMeasuredHeight());
                        Rect previous = null;
                        View previousParent = null;
                        for (Button button : buttons) {
                            assertTrue(button.getText().toString(), button.getHeight() >= activity.dp(48));
                            Rect box = bounds(button, root);
                            if (previous != null && previousParent == button.getParent()) {
                                assertTrue("按钮净间距", box.top - previous.bottom >= activity.dp(8));
                            }
                            assertTrue("按钮溢出", box.left >= 0 && box.right <= width);
                            previous = box;
                            previousParent = (View) button.getParent();
                        }
                        File directory = new File(System.getProperty("feiq.previewDir"));
                        assertTrue(directory.isDirectory() || directory.mkdirs());
                        Bitmap bitmap = Bitmap.createBitmap(width, root.getHeight(), Bitmap.Config.ARGB_8888);
                        root.draw(new Canvas(bitmap));
                        File output = new File(directory, "clipboard-settings-" + dark + "-" + large + ".png");
                        try (OutputStream stream = new FileOutputStream(output)) {
                            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream));
                        } finally {
                            bitmap.recycle();
                            dialog.dismiss();
                        }
                        Shadows.shadowOf(Looper.getMainLooper()).idle();
                    }
                }
            }
        } finally {
            sc.destroy();
        }
    }

    @Test @Config(shadows = RestrictedAssistActivity.class)
    public void backgroundSettingsExplainActualStateAndDoNotEnableWithoutAssist() throws Exception {
        SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).commit();
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(sc.get(), ChatService.class), sc.get().onBind(new Intent()));
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            activity.backgroundSettingsUi.show();
            Dialog dialog = ShadowDialog.getLatestDialog();
            List<View> controls = views(dialog.getWindow().getDecorView());
            Switch toggle = (Switch) controls.stream().filter(view -> view instanceof Switch).findFirst().get();
            assertFalse(toggle.isChecked());
            toggle.setChecked(true);
            assertFalse(toggle.isChecked());
            assertFalse(prefs.getBoolean(BackgroundRuntime.ENABLED, false));
            assertFalse(controls.stream().anyMatch(view -> view instanceof Button
                    && "添加飞Q快捷开关".contentEquals(((Button) view).getText())));
            Intent opened = Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity();
            assertNotNull(opened);
            assertEquals(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS, opened.getAction());
            Button assist = (Button) controls.stream().filter(view -> view instanceof Button
                    && "开启后台辅助".contentEquals(((Button) view).getText())).findFirst().get();
            prefs.edit().putBoolean(BackgroundRuntime.ENABLED, true).commit();
            assist.performClick();
            Intent reopen = Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity();
            assertNotNull("保留开启意愿但辅助撤权后仍可直接跳转", reopen);
            assertEquals(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS, reopen.getAction());
            assertTrue(prefs.getBoolean(BackgroundRuntime.ENABLED, false));
            dialog.dismiss();
        } finally {
            sc.destroy();
        }
    }
}
