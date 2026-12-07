package org.feiqlight.android;

import android.app.Dialog;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadows.ShadowDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public class SettingsAboutTest {
    private org.robolectric.android.controller.ServiceController<ChatService> service;

    @org.junit.Before public void bindService() {
        service = Robolectric.buildService(ChatService.class).create();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new android.content.ComponentName(service.get(), ChatService.class), service.get().onBind(new Intent()));
    }

    @org.junit.After public void closeService() { service.destroy(); }

    @Test public void aboutTabKeepsPendingSettingsAndOpensRepository() {
        try (ActivityController<MainActivity> activity = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = activity.get();
            a.settingsUi.settings();
            Dialog dialog = ShadowDialog.getLatestDialog();
            try {
                View root = dialog.getWindow().getDecorView();
                EditText name = first(root.findViewWithTag("settings-page:0"), EditText.class);
                name.setText("尚未保存的昵称");
                root.findViewWithTag("settings-tab:4").performClick();
                View about = root.findViewWithTag("settings-page:4");
                assertEquals(View.VISIBLE, about.getVisibility());
                assertTrue(text(about, "Android  " + BuildConfig.VERSION_NAME));
                assertNotNull(description(about, "关于：检查更新"));
                description(about, "GitHub 仓库：github.com/noway1467/fq").performClick();
                Intent opened = shadowOf(a).getNextStartedActivity();
                assertEquals(UpdateChecker.REPOSITORY, opened.getDataString());
                root.findViewWithTag("settings-tab:0").performClick();
                assertEquals("尚未保存的昵称", name.getText().toString());
                assertNotEquals("尚未保存的昵称", a.getSharedPreferences("settings",0).getString("name", ""));
            } finally { dialog.dismiss(); }
        }
    }

    @Test public void mainAboutEntrySelectsAboutTabWithoutStartingUpdateRequest() {
        try (ActivityController<MainActivity> activity = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = activity.get();
            a.navigationMenusUi.showAbout();
            Dialog dialog = ShadowDialog.getLatestDialog();
            try {
                View root = dialog.getWindow().getDecorView();
                assertEquals(View.VISIBLE, root.findViewWithTag("settings-page:4").getVisibility());
                assertTrue(root.findViewWithTag("settings-tab:4").isSelected());
                assertNull(a.updateDialog);
            } finally { dialog.dismiss(); }
        }
    }

    private static boolean text(View root, String prefix) {
        if (root instanceof TextView && ((TextView)root).getText().toString().startsWith(prefix)) return true;
        if (root instanceof ViewGroup) for (int i=0;i<((ViewGroup)root).getChildCount();i++)
            if (text(((ViewGroup)root).getChildAt(i), prefix)) return true;
        return false;
    }
    private static View description(View root, String value) {
        if (value.contentEquals(root.getContentDescription()==null ? "" : root.getContentDescription())) return root;
        if (root instanceof ViewGroup) for (int i=0;i<((ViewGroup)root).getChildCount();i++) {
            View found=description(((ViewGroup)root).getChildAt(i), value);
            if (found!=null) return found;
        }
        return null;
    }
    private static <T extends View> T first(View root, Class<T> type) {
        if (type.isInstance(root)) return type.cast(root);
        if (root instanceof ViewGroup) for (int i=0;i<((ViewGroup)root).getChildCount();i++) {
            T found=first(((ViewGroup)root).getChildAt(i), type);
            if (found!=null) return found;
        }
        return null;
    }
}
