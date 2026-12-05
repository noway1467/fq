package org.feiqlight.android;

import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Looper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.feiqlight.android.core.LanNode;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
public final class ConnectionRestoreTest {
    @Test @Config(shadows = CollaborationTest.FailingCommitEditor.class)
    public void failedIntentSaveDoesNotStartNodeAndRollsBackOnlyItsKey() throws Exception {
        android.app.Application app = RuntimeEnvironment.getApplication();
        SharedPreferences prefs = app.getSharedPreferences("settings", 0);
        prefs.edit().clear().putString("unrelated", "保留").commit();
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        AtomicInteger nodes = new AtomicInteger();
        try {
            settle(service);
            service.connectionFactory = (settings, listener) -> {
                nodes.incrementAndGet();
                throw new AssertionError("保存失败后不应创建节点");
            };
            CollaborationTest.FailingCommitEditor.failures = 1;
            assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(new Intent(), 0, 1));
            settle(service);
            assertFalse(prefs.contains("connection_enabled"));
            assertEquals("保留", prefs.getString("unrelated", ""));
            assertEquals(0, nodes.get());
            assertFalse(service.connectionActive());
        } finally {
            CollaborationTest.FailingCommitEditor.failures = 0;
            controller.destroy();
            assertTrue(service.io.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void restoreFailuresStopAfterThreeAndPauseCancelsPendingRequests() throws Exception {
        android.app.Application app = RuntimeEnvironment.getApplication();
        app.getSharedPreferences("settings", 0).edit().clear().putString("login", "bounded-restore")
                .putBoolean("auto_connect", true).putBoolean("connection_enabled", true).commit();
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        ActivityController<MainActivity> activity = null;
        try {
            settle(service);
            service.connectionFactory = (settings, listener) -> { throw new IllegalStateException("恢复失败"); };
            shadowOf(app).setComponentNameAndServiceForBindService(
                    new ComponentName(service, ChatService.class), service.onBind(new Intent()));
            restoreRequests();
            activity = Robolectric.buildActivity(MainActivity.class).setup();
            List<Intent> requests = restoreRequests();
            assertEquals(1, requests.size());
            service.onStartCommand(requests.get(0), 0, 1);
            settle(service);
            activity.pause();
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30));
            assertTrue("暂停页面仍发出恢复请求", restoreRequests().isEmpty());
            activity.resume();
            settle(service);
            for (int number = 2; number <= 3; number++) {
                requests = restoreRequests();
                if (requests.isEmpty()) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(6));
                    requests = restoreRequests();
                }
                assertEquals(1, requests.size());
                service.onStartCommand(requests.get(0), 0, number);
                settle(service);
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60));
            assertTrue("本轮三次失败后必须停止", restoreRequests().isEmpty());
            activity.pause().resume();
            assertEquals("再次回到前台可以重新检查", 1, restoreRequests().size());
            service.disconnect();
            settle(service);
            service.onStartCommand(new Intent().setAction("restore"), 0, 5);
            settle(service);
            assertFalse("迟到自动恢复反转了用户断开", ChatService.shouldRestoreConnection(app));
            assertFalse(service.connectionActive());
        } finally {
            if (activity != null) activity.pause().stop().destroy();
            controller.destroy();
            assertTrue(service.io.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void explicitRequestSavesIntentBeforeConnectionWorkerRuns() throws Exception {
        SharedPreferences prefs = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0);
        prefs.edit().clear().putBoolean("connection_enabled", false).commit();
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        int port = TestPorts.chat();
        try {
            settle(service);
            service.connectionFactory = (settings, listener) ->
                    new LanNode(port, true, "persist-request", "host", "连接意愿测试", "", listener);
            service.io.execute(() -> {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("测试队列未释放");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            service.onStartCommand(new Intent(), 0, 1);
            assertTrue("连接请求已接受，但恢复意愿尚未可靠保存", prefs.getBoolean("connection_enabled", false));
            service.disconnect();
            assertFalse(prefs.getBoolean("connection_enabled", true));
            release.countDown();
            settle(service);
            assertFalse("旧建连完成不能反转主动停止", prefs.getBoolean("connection_enabled", true));
            assertFalse(service.online());
        } finally {
            release.countDown();
            controller.destroy();
            assertTrue(service.io.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test public void failedForegroundRestoreRetriesWithoutReopeningActivity() throws Exception {
        android.app.Application app = RuntimeEnvironment.getApplication();
        app.getSharedPreferences("settings", 0).edit().clear()
                .putString("login", "restore-installed")
                .putBoolean("auto_connect", true)
                .putBoolean("connection_enabled", true).commit();
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        AtomicInteger attempts = new AtomicInteger();
        int port = TestPorts.chat();
        ActivityController<MainActivity> activity = null;
        try {
            settle(service);
            service.connectionFactory = (settings, listener) -> {
                if (attempts.incrementAndGet() == 1) throw new IllegalStateException("首次恢复失败");
                return new LanNode(port, true, "restore-retry", "host", "恢复测试", "", listener);
            };
            shadowOf(app).setComponentNameAndServiceForBindService(
                    new ComponentName(service, ChatService.class), service.onBind(new Intent()));
            restoreRequests();
            activity = Robolectric.buildActivity(MainActivity.class).setup();
            settle(service);
            List<Intent> first = restoreRequests();
            assertEquals(1, first.size());
            service.onStartCommand(first.get(0), 0, 1);
            settle(service);
            assertFalse(service.online());
            assertEquals("连接失败", service.status());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            List<Intent> retry = restoreRequests();
            assertEquals("同一页面的首次失败永久挡住了自动恢复", 1, retry.size());
            service.onStartCommand(retry.get(0), 0, 2);
            settle(service);
            assertTrue(service.online());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20));
            assertTrue("成功后不应继续提交恢复", restoreRequests().isEmpty());
            service.disconnect();
            settle(service);
            activity.pause().stop().start().resume();
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20));
            assertTrue("主动断开后不能自动复活", restoreRequests().isEmpty());
        } finally {
            if (activity != null) activity.pause().stop().destroy();
            controller.destroy();
            assertTrue(service.io.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    private static List<Intent> restoreRequests() {
        List<Intent> result = new ArrayList<>();
        Intent intent;
        while ((intent = shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService()) != null) {
            if ("restore".equals(intent.getAction())) result.add(intent);
        }
        return result;
    }

    static void settle(ChatService service) throws Exception {
        for (int pass = 0; pass < 3; pass++) {
            service.io.submit(() -> { }).get(5, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
        }
    }
}
