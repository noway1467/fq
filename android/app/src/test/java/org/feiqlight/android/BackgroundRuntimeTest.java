package org.feiqlight.android;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Looper;
import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(org.robolectric.RobolectricTestRunner.class)
@Config(sdk = 35)
public class BackgroundRuntimeTest {
    private Context context;
    private BackgroundRuntime runtime;
    private SharedPreferences prefs;
    private ServiceController<BackgroundAssistService> assist;
    private final List<Intent> starts = new ArrayList<>();

    @Before public void setup() throws Exception {
        Field instance = BackgroundRuntime.class.getDeclaredField("instance");
        instance.setAccessible(true);
        instance.set(null, null);
        context = RuntimeEnvironment.getApplication();
        prefs = context.getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("auto_connect", false).commit();
        runtime = BackgroundRuntime.get(context);
        runtime.bootCount = () -> 7;
        runtime.starter = starts::add;
    }

    private void bind() {
        assist = Robolectric.buildService(BackgroundAssistService.class).create();
        assist.get().onServiceConnected();
    }

    @After public void close() {
        CollaborationTest.FailingCommitEditor.failures = 0;
        if (assist != null) assist.destroy();
        runtime.assistRecovery.close();
    }

    @Test @Config(shadows = CollaborationTest.FailingCommitEditor.class)
    public void taskVisibilityPreferenceIsIndependentAndFailedSaveRestoresMissingKey() throws Exception {
        assertTrue(runtime.hideRecents());
        prefs.edit().putString("unrelated", "保留").commit();
        CollaborationTest.FailingCommitEditor.failures = 1;
        assertThrows(IOException.class, () -> runtime.setHideRecents(false));
        assertFalse(prefs.contains(BackgroundRuntime.HIDE_RECENTS));
        assertTrue(runtime.hideRecents());
        runtime.setHideRecents(false);
        assertFalse(runtime.hideRecents());
        runtime.stopIntent();
        assertFalse("关闭常驻不覆盖卡片偏好", runtime.hideRecents());
        assertEquals("保留", prefs.getString("unrelated", ""));
    }

    @Test public void defaultsRequireAssistAndUserStopInvalidatesDelayedStart() throws Exception {
        assertFalse(runtime.enabled());
        assertThrows(IOException.class, () -> runtime.setEnabled(true));
        assertTrue(starts.isEmpty());
        bind();
        runtime.setEnabled(true);
        assertTrue(runtime.enabled());
        assertTrue(runtime.allowed());
        assertEquals(1, starts.size());
        Intent delayed = starts.get(0);
        assertTrue(runtime.accepts(delayed));
        prefs.edit().putString("name", "保留昵称").commit();
        runtime.setEnabled(false);
        assertFalse(runtime.allowed());
        assertFalse(prefs.getBoolean("connection_enabled", true));
        assertFalse(runtime.accepts(delayed));
        runtime.recover();
        runtime.assistConnected(assist.get());
        assertEquals(1, starts.size());
        assertEquals("保留昵称", prefs.getString("name", ""));
    }

    @Test public void bootChangeNeverStartsUntilExplicitOpenAndMissingBootBlocksRecovery() throws Exception {
        bind();
        runtime.setEnabled(true);
        runtime.bootCount = () -> 8;
        assertFalse(runtime.allowed());
        runtime.recover();
        assertEquals(1, starts.size());
        assertTrue(runtime.status().contains("点击恢复"));
        runtime.openedByUser();
        assertTrue(runtime.sameBoot());
        runtime.bootCount = () -> -1;
        assertFalse(runtime.allowed());
        assertThrows(IOException.class, () -> runtime.setEnabled(true));
    }

    @Test @Config(shadows = CollaborationTest.FailingCommitEditor.class)
    public void failedSaveRollsBackOwnKeysAndMissingState() throws Exception {
        bind();
        prefs.edit().putBoolean("keep_background", false).putString("name", "不能覆盖").commit();
        CollaborationTest.FailingCommitEditor.failures = 1;
        assertThrows(IOException.class, () -> runtime.setEnabled(true));
        assertFalse(prefs.contains(BackgroundRuntime.ENABLED));
        assertFalse(prefs.contains(BackgroundRuntime.BOOT));
        assertFalse(prefs.contains("connection_enabled"));
        assertFalse(prefs.getBoolean("keep_background", true));
        assertEquals("不能覆盖", prefs.getString("name", ""));
        assertTrue(starts.isEmpty());
    }

    @Test public void rejectedBackgroundStartIsLimitedAndExplicitRetryWorks() throws Exception {
        bind();
        int[] requests = {0};
        runtime.starter = intent -> {
            requests[0]++;
            throw new IllegalStateException("系统拒绝");
        };
        runtime.setEnabled(true);
        assertTrue(runtime.enabled());
        assertFalse(runtime.active());
        assertTrue(runtime.canRetry());
        assertTrue(runtime.status().contains("点击恢复"));
        runtime.recover();
        runtime.recover();
        assertEquals(1, requests[0]);
        runtime.setEnabled(true);
        assertEquals(2, requests[0]);
        runtime.setEnabled(false);
        assertFalse(runtime.canRetry());
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20));
        runtime.recover();
        assertEquals(2, requests[0]);
    }

    @Test public void menuAndNotificationStopPersistIntentBeforeDisconnect() throws Exception {
        bind();
        runtime.setEnabled(true);
        ServiceController<ChatService> chat = Robolectric.buildService(ChatService.class).create();
        try {
            chat.get().onStartCommand(new Intent().setAction("stop"), 0, 1);
            assertFalse(runtime.enabled());
            assertFalse(prefs.getBoolean("connection_enabled", true));
            runtime.recover();
            assertEquals(1, starts.size());
        } finally {
            chat.destroy();
        }
    }
}
