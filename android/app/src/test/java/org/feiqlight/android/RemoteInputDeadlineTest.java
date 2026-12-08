package org.feiqlight.android;

import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.feiqlight.android.core.ToolsHttp;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAccessibilityNodeInfo;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, shadows = RemoteInputDeadlineTest.InputNode.class)
public final class RemoteInputDeadlineTest {
    @Implements(AccessibilityNodeInfo.class)
    public static class InputNode extends ShadowAccessibilityNodeInfo {
        static AccessibilityNodeInfo focused;
        static Runnable refreshing;
        static int refreshes;
        @Implementation protected AccessibilityNodeInfo findFocus(int kind) { return focused; }
        @Implementation protected boolean refresh() {
            refreshes++;
            if (refreshing != null) refreshing.run();
            return true;
        }
    }

    private static void await(CountDownLatch latch) {
        try { assertTrue("请求没有按期结束", latch.await(7, TimeUnit.SECONDS)); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new AssertionError(error); }
    }

    private static final class Fixture implements AutoCloseable {
        final ServiceController<RemoteInputService> controller =
                Robolectric.buildService(RemoteInputService.class).create();
        final AccessibilityNodeInfo root = AccessibilityNodeInfo.obtain();
        final AccessibilityNodeInfo input = AccessibilityNodeInfo.obtain();
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final CountDownLatch finished = new CountDownLatch(1);
        final AtomicBoolean authorized = new AtomicBoolean(true);
        Runnable writing;
        int writes, selections, enters;

        Fixture() {
            root.setPackageName("org.example.notes");
            input.setEditable(true);
            input.setFocused(true);
            input.setText("原文");
            input.setTextSelection(2, 2);
            InputNode.focused = input;
            InputNode.refreshing = null;
            InputNode.refreshes = 0;
            Shadows.shadowOf(input).setOnPerformActionListener((action, args) -> {
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    writes++;
                    if (writing != null) writing.run();
                } else if (action == AccessibilityNodeInfo.ACTION_SET_SELECTION) selections++;
                else if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId()) enters++;
                return true;
            });
            Shadows.shadowOf(controller.get()).setRootInActiveWindow(root);
            controller.get().onServiceConnected();
        }

        CompletableFuture<Throwable> execute(String type) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    RemoteInputService.execute(new JSONObject().put("type", type).put("text", "追加"),
                            720, 1280, authorized::get);
                    return null;
                } catch (Exception failure) {
                    return failure;
                } finally { finished.countDown(); }
            }, worker);
        }

        Throwable pump(CompletableFuture<Throwable> result) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!result.isDone() && System.nanoTime() < deadline) {
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                Thread.sleep(10);
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            return result.get(1, TimeUnit.SECONDS);
        }

        public void close() {
            controller.destroy();
            worker.shutdownNow();
            root.recycle();
            input.recycle();
            InputNode.focused = null;
            InputNode.refreshing = null;
        }
    }

    private static void assertCode(int expected, Throwable failure) {
        assertTrue(String.valueOf(failure), failure instanceof ToolsHttp.Failure);
        assertEquals(expected, ((ToolsHttp.Failure)failure).code);
    }

    @Test public void slowRefreshAfterTimeoutCannotWriteOrMoveSelection() throws Exception {
        try (Fixture f = new Fixture()) {
            InputNode.refreshing = () -> await(f.finished);
            assertCode(408, f.pump(f.execute("text")));
            assertEquals(1, InputNode.refreshes);
            assertEquals(0, f.writes);
            assertEquals(0, f.selections);
        }
    }

    @Test public void requestExpiredInMainQueueNeverReadsOrWrites() throws Exception {
        try (Fixture f = new Fixture()) {
            CompletableFuture<Throwable> request = f.execute("text");
            assertCode(408, request.get(6, TimeUnit.SECONDS));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(0, InputNode.refreshes);
            assertEquals(0, f.writes);
        }
    }

    @Test public void revocationDuringRefreshBlocksTextAndImeEnter() throws Exception {
        for (String type : new String[] {"text", "phone-enter"}) {
            try (Fixture f = new Fixture()) {
                InputNode.refreshing = () -> f.authorized.set(false);
                assertCode(409, f.pump(f.execute(type)));
                assertEquals(0, f.writes);
                assertEquals(0, f.enters);
                assertEquals(0, f.selections);
            }
        }
    }

    @Test public void textAlreadyDispatchedBeforeTimeoutDoesNotDispatchLateSelection() throws Exception {
        try (Fixture f = new Fixture()) {
            f.writing = () -> await(f.finished);
            assertCode(408, f.pump(f.execute("text")));
            assertEquals(1, f.writes);
            assertEquals(0, f.selections);
        }
    }

    @Test public void healthyRequestsStillWriteAndConfirmIme() throws Exception {
        for (String type : new String[] {"text", "phone-enter"}) {
            try (Fixture f = new Fixture()) {
                assertNull(f.pump(f.execute(type)));
                assertEquals(type.equals("text") ? 1 : 0, f.writes);
                assertEquals(type.equals("text") ? 1 : 0, f.selections);
                assertEquals(type.equals("phone-enter") ? 1 : 0, f.enters);
            }
        }
    }
}
