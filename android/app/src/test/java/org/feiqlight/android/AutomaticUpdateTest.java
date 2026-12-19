package org.feiqlight.android;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.Switch;
import android.widget.TextView;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public final class AutomaticUpdateTest {
    private SharedPreferences settings, state;
    private org.robolectric.android.controller.ServiceController<ChatService> service;
    private final AtomicLong now = new AtomicLong(1796553600000L);

    @Before public void prepare() {
        settings = RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0);
        settings.edit().clear().putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        state = RuntimeEnvironment.getApplication().getSharedPreferences("update-test", 0);
        state.edit().clear().commit();
        service = Robolectric.buildService(ChatService.class).create();
        shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new android.content.ComponentName(service.get(), ChatService.class),
                service.get().onBind(new android.content.Intent()));
    }

    @org.junit.After public void cleanup() { service.destroy(); }

    private UpdateChecker release(String version) {
        return release(version, "");
    }

    private UpdateChecker release(String version, String notes) {
        return new UpdateChecker(version, UpdateChecker.REPOSITORY + "/releases/tag/v" + version, notes);
    }

    @Test public void automaticAndManualShareRequestAndPersistThrottle() throws Exception {
        AtomicInteger count = new AtomicInteger();
        CountDownLatch finish = new CountDownLatch(1);
        UpdateChecks checks = new UpdateChecks(state, () -> {
            count.incrementAndGet();
            assertTrue(finish.await(5, TimeUnit.SECONDS));
            return release("9.0.0");
        }, now::get);
        int revBefore = checks.manualRevision();
        CompletableFuture<UpdateChecker> automatic = checks.check(false);
        CompletableFuture<UpdateChecker> manual = checks.check(true);
        assertSame(automatic, manual);
        assertTrue(checks.manualRevision() > revBefore);
        finish.countDown();
        UpdateChecker taken = manual.get(5, TimeUnit.SECONDS);
        assertEquals(1, count.get());
        assertNotNull(checks.unseen());
        checks.notified(taken);
        assertNull(checks.unseen());
        assertFalse(checks.due());
        assertTrue(checks.statusSummary().contains("9.0.0"));
        assertFalse(new UpdateChecks(state, () -> release("9.0.0"), now::get).due());
        now.addAndGet(TimeUnit.DAYS.toMillis(1));
        assertTrue(checks.due());
    }

    @Test public void unseenResultSurvivesRecreationButSameVersionNeverRepeats() throws Exception {
        UpdateChecks checks = new UpdateChecks(state, () -> release("9.0.0"), now::get);
        checks.check(false).get(5, TimeUnit.SECONDS);
        checks = new UpdateChecks(state, () -> release("9.0.0"), now::get);
        assertNotNull(checks.unseen());
        checks.notified(checks.unseen());
        now.addAndGet(TimeUnit.DAYS.toMillis(1));
        checks.check(false).get(5, TimeUnit.SECONDS);
        assertNull(checks.unseen());
        now.addAndGet(-TimeUnit.DAYS.toMillis(2));
        assertTrue(checks.due());
    }

    @Test public void failureCoolsDownButManualRetryIsAvailableImmediately() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        UpdateChecks checks = new UpdateChecks(state, () -> {
            if (attempts.incrementAndGet() == 1) throw new IOException("离线");
            return release(BuildConfig.VERSION_NAME);
        }, now::get);
        assertThrows(java.util.concurrent.ExecutionException.class, () -> checks.check(false).get(5, TimeUnit.SECONDS));
        assertFalse(checks.due());
        checks.check(true).get(5, TimeUnit.SECONDS);
        assertEquals(2, attempts.get());
        assertNull(checks.unseen());
        state.edit().remove("success").apply();
        now.addAndGet(TimeUnit.MINUTES.toMillis(15));
        assertTrue(checks.due());
    }

    private ActivityController<MainActivity> activity(UpdateChecks checks) {
        ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).create();
        controller.get().updateUi.checks = checks;
        return controller.start().resume().visible().windowFocusChanged(true);
    }

    private void idle(long milliseconds) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(milliseconds));
    }

    private void complete() throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (state.getString("version", "").isEmpty() && System.nanoTime() < until) Thread.sleep(10);
        assertFalse(state.getString("version", "").isEmpty());
        idle(1);
    }

    @Test public void foregroundDelaysCheckAndSavedDisableRejectsLateResult() throws Exception {
        AtomicInteger count = new AtomicInteger();
        CountDownLatch finish = new CountDownLatch(1), started = new CountDownLatch(1);
        UpdateChecks checks = new UpdateChecks(state, () -> {
            count.incrementAndGet();
            started.countDown();
            assertTrue(finish.await(5, TimeUnit.SECONDS));
            return release("9.0.0");
        }, now::get);
        try (ActivityController<MainActivity> controller = activity(checks)) {
            idle(4000);
            assertEquals(0, count.get());
            idle(1000);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            MainActivity a = controller.get();
            a.settingsUi.settings(4);
            Dialog settingsDialog = ShadowDialog.getLatestDialog();
            Switch toggle = (Switch)find(settingsDialog.getWindow().getDecorView(), "自动检查更新");
            assertTrue(toggle.isChecked());
            toggle.setChecked(false);
            find(settingsDialog.getWindow().getDecorView(), "保存").performClick();
            assertFalse(settings.getBoolean(UpdateUi.SETTING, true));
            finish.countDown();
            complete();
            assertSame(settingsDialog, ShadowDialog.getLatestDialog());
            assertFalse(settingsDialog.isShowing());
        } finally { finish.countDown(); }
    }

    @Test public void backgroundCompletionWaitsUntilForegroundAndShowsOnlyOnce() throws Exception {
        CountDownLatch finish = new CountDownLatch(1), started = new CountDownLatch(1);
        UpdateChecks checks = new UpdateChecks(state, () -> {
            started.countDown();
            assertTrue(finish.await(5, TimeUnit.SECONDS));
            return release("9.0.0", "- **修复握手**：兼容 Win7 服务端");
        }, now::get);
        try (ActivityController<MainActivity> controller = activity(checks)) {
            idle(5000);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            controller.windowFocusChanged(false).pause();
            finish.countDown();
            complete();
            assertNull(ShadowDialog.getLatestDialog());
            controller.resume().windowFocusChanged(true);
            idle(5001);
            Dialog prompt = ShadowDialog.getLatestDialog();
            assertNotNull(prompt);
            assertTrue(prompt.isShowing());
            View root = prompt.getWindow().getDecorView();
            assertNotNull(find(root, "打开下载页"));
            assertNotNull(find(root, "更新日志"));
            TextView notesView = root.findViewWithTag("update-notes");
            assertNotNull(notesView);
            assertEquals("• 修复握手：兼容 Win7 服务端", notesView.getText().toString());
            prompt.dismiss();
            controller.windowFocusChanged(false).windowFocusChanged(true);
            idle(5001);
            assertSame(prompt, ShadowDialog.getLatestDialog());
            assertFalse(prompt.isShowing());
        } finally { finish.countDown(); }
    }

    @Test public void manualCheckShowsReleaseNotesAndHidesCardWhenEmpty() throws Exception {
        UpdateChecks withNotes = new UpdateChecks(state,
                () -> release("9.0.0", "- **测试日志**：展示新版更新说明"), now::get);
        try (ActivityController<MainActivity> controller = activity(withNotes)) {
            MainActivity a = controller.get();
            a.navigationMenusUi.checkUpdates();
            complete();
            Dialog dialog = a.updateDialog;
            assertNotNull(dialog);
            assertTrue(dialog.isShowing());
            View root = dialog.getWindow().getDecorView();
            assertEquals(View.VISIBLE, root.findViewWithTag("update-notes-card").getVisibility());
            assertEquals("• 测试日志：展示新版更新说明",
                    ((TextView) root.findViewWithTag("update-notes")).getText().toString());
            assertEquals(View.VISIBLE, find(root, "打开下载页").getVisibility());
            dialog.dismiss();
        }
        state.edit().clear().commit();
        UpdateChecks sameWithoutNotes = new UpdateChecks(state,
                () -> release(BuildConfig.VERSION_NAME, ""), now::get);
        try (ActivityController<MainActivity> controller = activity(sameWithoutNotes)) {
            MainActivity a = controller.get();
            a.navigationMenusUi.checkUpdates();
            complete();
            Dialog dialog = a.updateDialog;
            assertNotNull(dialog);
            View root = dialog.getWindow().getDecorView();
            assertEquals(View.GONE, root.findViewWithTag("update-notes-card").getVisibility());
            dialog.dismiss();
        }
    }

    @Test public void manualWorksWhenDisabledAndClosingItsDialogPreventsLatePopup() throws Exception {
        settings.edit().putBoolean(UpdateUi.SETTING, false).commit();
        CountDownLatch finish = new CountDownLatch(1);
        UpdateChecks checks = new UpdateChecks(state, () -> {
            assertTrue(finish.await(5, TimeUnit.SECONDS));
            return release("9.0.0");
        }, now::get);
        try (ActivityController<MainActivity> controller = activity(checks)) {
            MainActivity a = controller.get();
            idle(5001);
            assertTrue(checks.due());
            a.navigationMenusUi.checkUpdates();
            Dialog result = a.updateDialog;
            assertTrue(result.isShowing());
            a.navigationMenusUi.checkUpdates();
            assertSame(result, a.updateDialog);
            result.dismiss();
            finish.countDown();
            complete();
            assertSame(result, ShadowDialog.getLatestDialog());
            assertFalse(result.isShowing());
            // 提前关闭手动检查窗口，未展示的新版不能误记为已提醒。
            assertNotNull(checks.unseen());
            assertTrue(checks.statusSummary().contains("9.0.0"));
        } finally { finish.countDown(); }
    }

    @Test public void savedOffSurvivesRecreationAndSavingAnotherPage() {
        try (ActivityController<MainActivity> controller = activity(new UpdateChecks(state,
                () -> release(BuildConfig.VERSION_NAME), now::get))) {
            MainActivity a = controller.get();
            a.settingsUi.settings(4);
            Dialog dialog = ShadowDialog.getLatestDialog();
            ((Switch)find(dialog.getWindow().getDecorView(), "自动检查更新")).setChecked(false);
            find(dialog.getWindow().getDecorView(), "保存").performClick();
            assertFalse(settings.getBoolean(UpdateUi.SETTING, true));
            a.settingsUi.settings();
            dialog = ShadowDialog.getLatestDialog();
            find(dialog.getWindow().getDecorView(), "保存").performClick();
            assertFalse(settings.getBoolean(UpdateUi.SETTING, true));
            controller.recreate();
            controller.get().settingsUi.settings(4);
            dialog = ShadowDialog.getLatestDialog();
            assertFalse(((Switch)find(dialog.getWindow().getDecorView(), "自动检查更新")).isChecked());
            dialog.dismiss();
        }
    }

    @Test @Config(shadows=CollaborationTest.FailingCommitEditor.class)
    public void failedSaveRestoresMissingAutoUpdateKey() {
        try (ActivityController<MainActivity> controller = activity(new UpdateChecks(state,
                () -> release(BuildConfig.VERSION_NAME), now::get))) {
            controller.get().settingsUi.settings(4);
            Dialog dialog = ShadowDialog.getLatestDialog();
            ((Switch)find(dialog.getWindow().getDecorView(), "自动检查更新")).setChecked(false);
            CollaborationTest.FailingCommitEditor.failures = 2;
            find(dialog.getWindow().getDecorView(), "保存").performClick();
            assertTrue(dialog.isShowing());
            assertFalse(settings.contains(UpdateUi.SETTING));
            assertTrue(settings.getBoolean(UpdateUi.SETTING, true));
            dialog.dismiss();
        } finally { CollaborationTest.FailingCommitEditor.failures = 0; }
    }

    private static View find(View root, String label) {
        if (label.contentEquals(root.getContentDescription() == null ? "" : root.getContentDescription())) return root;
        if (root instanceof TextView && label.contentEquals(((TextView)root).getText())) return root;
        if (root instanceof ViewGroup) for (int i = 0; i < ((ViewGroup)root).getChildCount(); i++) {
            View child = find(((ViewGroup)root).getChildAt(i), label);
            if (child != null) return child;
        }
        return null;
    }
}
