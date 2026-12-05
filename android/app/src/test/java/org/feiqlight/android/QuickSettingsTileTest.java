package org.feiqlight.android;

import android.content.Context;
import android.content.Intent;
import android.service.quicksettings.Tile;
import java.lang.reflect.Field;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(org.robolectric.RobolectricTestRunner.class)
@Config(sdk = 35, shadows = QuickSettingsTileTest.TileHost.class)
public class QuickSettingsTileTest {
    // Robolectric 4.16 的 ShadowTileService 未继承 ShadowService，销毁时会类型转换失败。
    @org.robolectric.annotation.Implements(android.service.quicksettings.TileService.class)
    public static class TileHost extends org.robolectric.shadows.ShadowService {
        @org.robolectric.annotation.RealObject android.service.quicksettings.TileService service;
        final Tile tile = org.robolectric.util.ReflectionHelpers.callConstructor(Tile.class);
        boolean locked;
        Runnable unlock;
        @org.robolectric.annotation.Implementation protected Tile getQsTile() { return tile; }
        @org.robolectric.annotation.Implementation protected boolean isLocked() { return locked; }
        @org.robolectric.annotation.Implementation protected void unlockAndRun(Runnable action) { unlock = action; }
        @org.robolectric.annotation.Implementation protected void startActivityAndCollapse(Intent intent) {
            service.startActivity(intent);
        }
        @org.robolectric.annotation.Implementation protected void startActivityAndCollapse(
                android.app.PendingIntent intent) throws android.app.PendingIntent.CanceledException {
            intent.send();
        }
    }
    @Test @Config(sdk = 28) public void legacyTileOpensSetupAndDoesNotInventActiveState() throws Exception {
        Field instance = BackgroundRuntime.class.getDeclaredField("instance");
        instance.setAccessible(true);
        instance.set(null, null);
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", 0).edit().clear().commit();
        ServiceController<FeiQTileService> tile = Robolectric.buildService(FeiQTileService.class).create();
        try {
            tile.get().onStartListening();
            assertEquals("飞Q", tile.get().getQsTile().getLabel());
            assertEquals(Tile.STATE_INACTIVE, tile.get().getQsTile().getState());
            tile.get().onClick();
            Intent opened = Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity();
            assertNotNull(opened);
            assertEquals(BackgroundRuntime.PAGE, opened.getAction());
            assertFalse(BackgroundRuntime.get(context).enabled());
        } finally {
            tile.get().onStopListening();
            tile.get().onDestroy();
        }
    }

    @Test public void currentTileReportsWaitingRatherThanEnabledPreference() throws Exception {
        Field instance = BackgroundRuntime.class.getDeclaredField("instance");
        instance.setAccessible(true);
        instance.set(null, null);
        Context context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("settings", 0).edit().clear()
                .putBoolean(BackgroundRuntime.ENABLED, true).putBoolean("connection_enabled", true)
                .putInt(BackgroundRuntime.BOOT, 7).commit();
        BackgroundRuntime.get(context).bootCount = () -> 7;
        ServiceController<FeiQTileService> tile = Robolectric.buildService(FeiQTileService.class).create();
        try {
            tile.get().onStartListening();
            assertEquals(Tile.STATE_INACTIVE, tile.get().getQsTile().getState());
            assertEquals("后台辅助未连接", tile.get().getQsTile().getSubtitle());
        } finally {
            tile.get().onStopListening();
            tile.get().onDestroy();
        }
    }

    @Test public void lockedClickWaitsAndDestroyedTileCannotRunLateUnlock() throws Exception {
        Field instance = BackgroundRuntime.class.getDeclaredField("instance");
        instance.setAccessible(true);
        instance.set(null, null);
        RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0).edit().clear().commit();
        ServiceController<FeiQTileService> controller = Robolectric.buildService(FeiQTileService.class).create();
        FeiQTileService tile = controller.get();
        TileHost host = org.robolectric.shadow.api.Shadow.extract(tile);
        host.locked = true;
        tile.onClick();
        assertNotNull(host.unlock);
        assertNull(Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity());
        tile.onDestroy();
        host.unlock.run();
        assertNull(Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity());
    }
}
