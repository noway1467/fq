package org.feiqlight.android;

import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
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
    public void failedSaveRestoresAutomaticSwitchesAndUntouchedSettings()throws Exception {
        Context context=RuntimeEnvironment.getApplication();SharedPreferences prefs=context.getSharedPreferences("settings",0);
        prefs.edit().putBoolean("auto_connect",false).putBoolean("connection_enabled",false).putBoolean(ReceivedStorage.AUTO,false).putBoolean(ReceivedStorage.AUTO_RETRY,false).putString("name","旧昵称").putString("unrelated","保留").commit();
        ServiceController<ChatService> service=Robolectric.buildService(ChatService.class).create();shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(new ComponentName(context,ChatService.class),service.get().onBind(new Intent()));
        try(ActivityController<MainActivity> activity=Robolectric.buildActivity(MainActivity.class).setup()){
            Method settings=MainActivity.class.getDeclaredMethod("settings");settings.setAccessible(true);settings.invoke(activity.get());Dialog dialog=ShadowDialog.getLatestDialog();View decor=dialog.getWindow().getDecorView();decor.findViewWithTag("settings-tab:2").performClick();
            for(View view:views(decor))if(view instanceof android.widget.Switch&&("自动接收文件".contentEquals(view.getContentDescription())||"自动重试收发".contentEquals(view.getContentDescription())))((android.widget.Switch)view).setChecked(true);
            Button save=(Button)views(decor).stream().filter(view->view instanceof Button&&"保存".contentEquals(((Button)view).getText())).findFirst().orElseThrow();
            CollaborationTest.FailingCommitEditor.failures=2;save.performClick();assertTrue(dialog.isShowing());assertFalse(new ReceivedStorage(context).automatic());assertFalse(new ReceivedStorage(context).autoRetry());assertEquals("保留",prefs.getString("unrelated",""));assertEquals("旧昵称",prefs.getString("name",""));
            CollaborationTest.FailingCommitEditor.failures=0;save.performClick();assertFalse(dialog.isShowing());assertTrue(new ReceivedStorage(context).automatic());assertTrue(new ReceivedStorage(context).autoRetry());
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
                limit.setText("6");save.performClick();assertFalse(dialog.isShowing());assertEquals(6,prefs.getInt("concurrent_receive_limit",3));
                prefs.edit().putInt("concurrent_receive_limit",3).commit();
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
}
