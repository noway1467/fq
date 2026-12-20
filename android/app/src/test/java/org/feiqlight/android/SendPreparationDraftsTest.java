package org.feiqlight.android;

import android.content.ComponentName;
import android.content.Intent;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.feiqlight.android.SendPreparationRecoveryTest.waitFor;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
public final class SendPreparationDraftsTest {
    private static long count(ChatService service) {
        return DatabaseUtils.queryNumEntries(service.store.getReadableDatabase(), "preparation_drafts");
    }

    @Test public void serviceRecreationRestoresOnlyManualDrafts() throws Exception {
        SendPreparationRecoveryTest.Fixture f = new SendPreparationRecoveryTest.Fixture();
        try {
            f.target.group = null;
            f.enqueue();
            String id = f.service.preparing(f.target.id()).get(0).id;
            assertEquals(1, count(f.service));
            f.controller.destroy();
            assertTrue(f.service.io.awaitTermination(5, TimeUnit.SECONDS));
            ServiceController<ChatService> restarted = Robolectric.buildService(ChatService.class).create();
            try {
                ChatService service = restarted.get();
                waitFor(service, () -> service.preparing(f.target.id()).size() == 1);
                SendPreparationQueue.Preparation draft = service.preparing(f.target.id()).get(0);
                assertEquals(id, draft.id);
                assertEquals(SendPreparationQueue.Phase.DRAFT, draft.phase);
                assertEquals("未发送 · 重启已中断", draft.state);
                assertEquals(f.uri, draft.uris.get(0));
                assertEquals(f.target.fingerprint, draft.target.fingerprint);
                assertEquals("", draft.target.group);
                assertEquals(0, service.queuedTransfers());
                assertTrue(service.store.history(f.target.id()).isEmpty());
                service.preparations.startNext();
                assertEquals(0, service.queuedTransfers());
                service.cancelPreparation(id);
                assertEquals(0, count(service));
                assertTrue(service.preparing(f.target.id()).isEmpty());
                assertTrue(new File(service.getFilesDir(), "recovery-source.txt").isFile());
            } finally {
                restarted.destroy();
            }
        } finally {
            if (!f.service.stopped) f.controller.destroy();
            f.local.close();
            f.remote.close();
        }
    }

    @Test public void invitationAndDraftDeletionCommitTogetherAndRetryOnce() throws Exception {
        try (SendPreparationRecoveryTest.Fixture f = new SendPreparationRecoveryTest.Fixture()) {
            f.online();
            SQLiteDatabase db = f.service.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_draft_delete BEFORE DELETE ON preparation_drafts "
                    + "BEGIN SELECT RAISE(ABORT,'模拟草稿交接失败'); END");
            f.enqueue();
            waitFor(f.service, () -> f.service.preparing(f.target.id()).stream()
                    .anyMatch(item -> item.phase == SendPreparationQueue.Phase.DRAFT));
            assertTrue(f.inbox.isEmpty());
            assertTrue(f.service.store.history(f.target.id()).isEmpty());
            assertEquals(1, count(f.service));
            SendPreparationQueue.Preparation draft = f.service.preparing(f.target.id()).get(0);
            db.execSQL("DROP TRIGGER deny_draft_delete");
            f.service.preparations.retry(draft);
            f.service.preparations.retry(draft);
            waitFor(f.service, () -> f.inbox.size() == 1 && f.service.preparing(f.target.id()).isEmpty());
            assertEquals(1, f.service.store.history(f.target.id()).size());
            assertEquals(0, count(f.service));
            assertEquals(1, f.inbox.size());
        }
    }

    @Test public void failedSaveOrDiscardKeepsTheCorrectOwner() throws Exception {
        try (SendPreparationRecoveryTest.Fixture f = new SendPreparationRecoveryTest.Fixture()) {
            SQLiteDatabase db = f.service.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_draft_insert BEFORE INSERT ON preparation_drafts "
                    + "BEGIN SELECT RAISE(ABORT,'模拟草稿保存失败'); END");
            f.enqueue();
            assertTrue(f.service.preparing(f.target.id()).isEmpty());
            assertEquals(0, f.service.queuedTransfers());
            assertEquals(0, count(f.service));
            db.execSQL("DROP TRIGGER deny_draft_insert");
            f.enqueue();
            f.service.cancelQueuedTransfers();
            waitFor(f.service, () -> f.service.preparing(f.target.id()).get(0).phase == SendPreparationQueue.Phase.DRAFT);
            SendPreparationQueue.Preparation draft = f.service.preparing(f.target.id()).get(0);
            db.execSQL("CREATE TRIGGER deny_draft_delete BEFORE DELETE ON preparation_drafts "
                    + "BEGIN SELECT RAISE(ABORT,'模拟丢弃失败'); END");
            f.service.cancelPreparation(draft.id);
            assertFalse(draft.canceled);
            assertEquals(1, f.service.preparing(f.target.id()).size());
            assertEquals(1, count(f.service));
            db.execSQL("DROP TRIGGER deny_draft_delete");
            f.service.cancelPreparation(draft.id);
            f.service.preparations.retry(draft);
            assertEquals(0, count(f.service));
            assertTrue(f.service.preparing(f.target.id()).isEmpty());
            assertTrue(f.inbox.isEmpty());
        }
    }

    @Test public void expiredPermissionAndRevokedIdentityKeepVisibleDraft() throws Exception {
        try (SendPreparationRecoveryTest.Fixture f = new SendPreparationRecoveryTest.Fixture()) {
            f.enqueue();
            f.service.cancelQueuedTransfers();
            waitFor(f.service, () -> f.service.preparing(f.target.id()).get(0).phase == SendPreparationQueue.Phase.DRAFT);
            SendPreparationQueue.Preparation draft = f.service.preparations.drafts.load().get(0);
            f.service.preparations.preparing.clear();
            f.service.preparations.preparing.add(draft);
            f.canRead = false;
            f.service.preparations.retry(draft);
            waitFor(f.service, () -> f.errors.stream().anyMatch(error -> error.contains("临时授权已失效"))
                    && f.service.preparing(f.target.id()).get(0).phase == SendPreparationQueue.Phase.DRAFT);
            assertEquals(1, count(f.service));
            assertTrue(f.inbox.isEmpty());
            assertTrue(f.service.preparing(f.target.id()).get(0).state.contains("重新选择"));
            f.service.forgetSecurity(f.target);
            waitFor(f.service, () -> !f.local.isPeerTrusted(f.target)
                    && f.service.preparing(f.target.id()).get(0).state.contains("设备信任已撤销"));
            f.service.preparations.retry(f.service.preparing(f.target.id()).get(0));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(1, count(f.service));
            assertEquals(0, f.service.queuedTransfers());
            assertTrue(f.errors.stream().anyMatch(error -> error.contains("配对已失效")));
        }
    }

    @Test public void stoppingOfflineSendSurvivesDeleteFailureAndNetworkSwitch() throws Exception {
        try (SendPreparationRecoveryTest.Fixture f = new SendPreparationRecoveryTest.Fixture()) {
            f.enqueue();
            SQLiteDatabase db = f.service.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER fail_cancel BEFORE DELETE ON preparation_drafts "
                    + "BEGIN SELECT RAISE(ABORT,'删除失败'); END");
            SendPreparationQueue.Preparation item = f.service.preparing(f.target.id()).get(0);
            f.service.cancelPreparation(item.id);
            waitFor(f.service, () -> item.phase == SendPreparationQueue.Phase.DRAFT);
            assertTrue(item.state.contains("已停止发送"));
            assertEquals(0, f.service.queuedTransfers());
            db.execSQL("DROP TRIGGER fail_cancel");
            f.service.getSharedPreferences("settings", 0).edit().putBoolean(ReceivedStorage.AUTO_RETRY, false).commit();
            f.service.busy.set(true);
            f.enqueue();
            f.switchNetwork();
            f.service.busy.set(false);
            waitFor(f.service, () -> f.service.preparing(f.target.id()).size() == 2
                    && f.service.preparing(f.target.id()).stream().allMatch(p -> p.phase == SendPreparationQueue.Phase.DRAFT));
            assertEquals(2, count(f.service));
            assertEquals(0, f.service.preparations.capturedBytes.get());
            // 夹具仅触发了底层断网，按真实刷新流程重新发布可用状态后再探测对端。
            f.local.refresh();
            assertTrue(f.local.networkAvailable());
            f.service.getSharedPreferences("settings", 0).edit().putBoolean(ReceivedStorage.AUTO_RETRY, true).commit();
            f.service.receiveSettingsChanged();
            f.online();
            assertNull(f.inbox.poll(250, TimeUnit.MILLISECONDS));
            assertTrue(f.service.store.history(f.target.id()).isEmpty());
            f.service.cancelPreparation(item.id);
            assertEquals(1, count(f.service));
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w400dp-h800dp-mdpi")
    public void draftCardsRenderActionsInBothThemes() throws Exception {
        for (boolean dark : new boolean[]{false, true}) {
            try (SendPreparationRecoveryTest.Fixture f = new SendPreparationRecoveryTest.Fixture()) {
                f.service.getSharedPreferences("settings", 0).edit()
                        .putBoolean("auto_connect", false).putBoolean("connection_enabled", false)
                        .putBoolean("follow_system_theme", false).putBoolean("dark_mode", dark).commit();
                f.enqueue();
                f.service.cancelQueuedTransfers();
                waitFor(f.service, () -> f.service.preparing(f.target.id()).get(0).phase == SendPreparationQueue.Phase.DRAFT);
                f.service.preparing(f.target.id()).get(0).state = "未发送 · 重启已中断";
                Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                        new ComponentName(f.service, ChatService.class), f.service.onBind(new Intent()));
                try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
                    MainActivity activity = controller.get();
                    activity.open(f.target.id());
                    waitFor(f.service, () -> activity.messages.findViewWithTag("preparation-warning") != null);
                    View decor = activity.getWindow().getDecorView();
                    int width = activity.getResources().getDisplayMetrics().widthPixels;
                    int height = activity.getResources().getDisplayMetrics().heightPixels;
                    decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
                    decor.layout(0, 0, width, height);
                    View warning = decor.findViewWithTag("preparation-warning");
                    assertNull(decor.findViewWithTag("preparation-resume"));
                    assertNull(decor.findViewWithTag("preparation-cancel"));
                    TextView name = decor.findViewWithTag("preparation-name");
                    assertEquals("source.txt", name.getText().toString());
                    TextView status = decor.findViewWithTag("preparation-status");
                    assertSame(status.getParent(), warning.getParent());
                    assertTrue(warning.getLeft() >= status.getRight());
                    assertTrue(warning.getWidth() >= activity.dp(44));
                    assertEquals("未发送 · 重启已中断", status.getText().toString());
                    assertEquals(0, status.getLayout().getEllipsisCount(0));
                    Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                    decor.draw(new Canvas(bitmap));
                    try (FileOutputStream out = new FileOutputStream(new File(
                            System.getProperty("feiq.previewDir"), "android-restarted-drafts-" + dark + ".png"))) {
                        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out));
                    } finally {
                        bitmap.recycle();
                    }
                    assertTrue(warning.performClick());
                    View menu = org.robolectric.shadows.ShadowDialog.getLatestDialog().getWindow().getDecorView();
                    Button retry = menu.findViewWithTag("preparation-resume");
                    Button discard = menu.findViewWithTag("preparation-delete");
                    assertEquals("重新发送", retry.getText().toString());
                    assertEquals("删除草稿", discard.getText().toString());
                    assertTrue(discard.performClick());
                    android.app.Dialog confirmation = org.robolectric.shadows.ShadowDialog.getLatestDialog();
                    assertTrue(confirmation.isShowing());
                    assertEquals(1, count(f.service));
                    confirmation.getWindow().getDecorView().findViewWithTag("sheet-primary").performClick();
                    assertEquals(0, count(f.service));
                    retry.performClick();
                    assertTrue(f.service.preparing(f.target.id()).isEmpty());
                }
            }
        }
    }
}
