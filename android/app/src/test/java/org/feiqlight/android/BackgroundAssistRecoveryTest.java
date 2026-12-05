package org.feiqlight.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.os.Looper;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBinder;
import org.robolectric.shadows.ShadowProcess;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, shadows = ShizukuClipboardTest.ShizukuApi.class, instrumentedPackages = {"rikka.shizuku"})
public final class BackgroundAssistRecoveryTest {
    private BackgroundRuntime runtime;
    private Context context;
    private final List<Intent> starts = new ArrayList<>();

    @Before public void setup() throws Exception {
        Field singleton = BackgroundRuntime.class.getDeclaredField("instance");
        singleton.setAccessible(true);
        BackgroundRuntime previous = (BackgroundRuntime) singleton.get(null);
        if (previous != null) previous.assistRecovery.close();
        singleton.set(null, null);
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", 0).edit().clear().commit();
        ShizukuClipboardTest.ShizukuApi.running = true;
        ShizukuClipboardTest.ShizukuApi.authorized = true;
        ShizukuClipboardTest.ShizukuApi.binds = 0;
        ShizukuClipboardTest.ShizukuApi.unbinds = 0;
        runtime = BackgroundRuntime.get(context);
        runtime.bootCount = () -> 7;
        runtime.starter = starts::add;
    }

    @After public void close() { runtime.assistRecovery.close(); }

    @Test public void permissionRequiredAndLateBindingCannotReviveUserStop() throws Exception {
        ShizukuClipboardTest.ShizukuApi.authorized = false;
        assertThrows(java.io.IOException.class, () -> runtime.setEnabled(true));
        assertEquals(0, ShizukuClipboardTest.ShizukuApi.binds);
        assertFalse(runtime.enabled());
        ShizukuClipboardTest.ShizukuApi.authorized = true;
        runtime.setEnabled(true);
        assertTrue(runtime.enabled());
        assertTrue(runtime.assistRecovery.busy());
        ServiceConnection delayed = ShizukuClipboardTest.ShizukuApi.connection;
        FakeControl control = new FakeControl();
        runtime.stopIntent();
        delayed.onServiceConnected(null, control);
        tick(30000);
        assertEquals(0, control.calls);
        assertEquals(1, ShizukuClipboardTest.ShizukuApi.binds);
        assertTrue(starts.isEmpty());
        assertFalse(runtime.allowed());
    }

    @Test public void restoresInPlaceAndReleasesTemporaryUserServiceBeforeActualAssistBinding() throws Exception {
        runtime.setEnabled(true);
        FakeControl control = new FakeControl();
        ShizukuClipboardTest.ShizukuApi.connection.onServiceConnected(null, control);
        await(() -> ShizukuClipboardTest.ShizukuApi.unbinds == 1);
        assertEquals(1, control.calls);
        assertTrue(starts.isEmpty());
        ServiceController<BackgroundAssistService> assist = Robolectric.buildService(BackgroundAssistService.class).create();
        try {
            assist.get().onServiceConnected();
            assertFalse(runtime.assistRecovery.busy());
            assertEquals(1, starts.size());
            assertTrue(runtime.accepts(starts.get(0)));
            runtime.stopIntent();
        } finally {
            assist.destroy();
        }
    }

    @Test public void failedBindingHasFiniteRetriesAndPermissionRevocationCancelsPendingWork() throws Exception {
        runtime.setEnabled(true);
        tick(16000);
        tick(16000);
        tick(30000);
        assertEquals("不能无限重绑", 3, ShizukuClipboardTest.ShizukuApi.binds);
        assertTrue(runtime.enabled());
        assertFalse(runtime.assistRecovery.busy());
        runtime.setEnabled(true);
        assertEquals(4, ShizukuClipboardTest.ShizukuApi.binds);
        ShizukuClipboardTest.ShizukuApi.authorized = false;
        tick(1000);
        assertFalse(runtime.assistRecovery.busy());
        tick(30000);
        assertEquals(4, ShizukuClipboardTest.ShizukuApi.binds);
        assertTrue("失去权限只停止运行，不覆盖意愿", runtime.enabled());
    }

    @Test public void userServicePreservesOtherAssistantsAndRefreshesSharedListBeforeWrite() throws Exception {
        int owner = 11000;
        ShadowProcess.setUid(2000);
        ShadowBinder.setCallingUid(owner);
        Context application = context;
        Context ownerContext = new ContextWrapper(application) {
            @Override public ApplicationInfo getApplicationInfo() {
                ApplicationInfo info = new ApplicationInfo(super.getApplicationInfo());
                info.uid = owner;
                return info;
            }
        };
        BackgroundAssistUserService control = new BackgroundAssistUserService(ownerContext);
        ComponentName own = new ComponentName(context.getPackageName(), BackgroundAssistService.class.getName());
        String other = "other.app/.Assist";
        String remote = context.getPackageName() + "/" + RemoteInputService.class.getName();
        List<String> writes = new ArrayList<>();
        int[] reads = {0};
        control.settings = new BackgroundAssistUserService.SettingsAccess() {
            @Override public String services() {
                return ++reads[0] == 1 ? other + ":" + own.flattenToShortString() + ":" + remote
                        : other + ":" + remote + ":new.app/.Assist";
            }
            @Override public void services(String value) { writes.add(value); }
            @Override public void enable() { }
        };
        assertNull(control.restoreAssist());
        assertEquals(other + ":" + remote, writes.get(0));
        assertEquals(other + ":" + remote + ":new.app/.Assist:" + own.flattenToString(), writes.get(1));
        ShadowBinder.setCallingUid(owner + 1);
        assertThrows(SecurityException.class, control::restoreAssist);
        assertThrows(SecurityException.class, control::cancel);
        assertEquals(2, writes.size());
    }

    @Test public void cancelDuringEnableDoesNotPerformLateComponentWrite() throws Exception {
        ShadowProcess.setUid(2000);
        ShadowBinder.setCallingUid(context.getApplicationInfo().uid);
        BackgroundAssistUserService control = new BackgroundAssistUserService(context);
        List<String> writes = new ArrayList<>();
        control.settings = new BackgroundAssistUserService.SettingsAccess() {
            @Override public String services() { return "other.app/.Assist"; }
            @Override public void services(String value) { writes.add(value); }
            @Override public void enable() { control.cancel(); }
        };
        assertTrue(control.restoreAssist().contains("取消"));
        assertTrue(writes.isEmpty());
    }

    private static final class FakeControl extends IBackgroundAssistControl.Stub {
        volatile int calls;
        @Override public String restoreAssist() {
            calls++;
            return null;
        }
        @Override public void cancel() { }
        @Override public void destroy() { }
    }

    private static void tick(long milliseconds) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(milliseconds));
    }

    private static void await(java.util.function.BooleanSupplier ready) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!ready.getAsBoolean() && System.nanoTime() < end) {
            tick(10);
            Thread.sleep(5);
        }
        assertTrue("等待辅助恢复回调超时", ready.getAsBoolean());
    }
}
