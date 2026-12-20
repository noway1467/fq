package org.feiqlight.android;

import android.app.Dialog;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.net.Uri;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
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
import static org.feiqlight.android.SendPreparationRecoveryTest.field;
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

    @Test public void mediaBudgetChangesKeepMenusAndConfirmationsUntilTheirPreparationExpires() throws Exception {
        try (SendPreparationRecoveryTest.Fixture f = new SendPreparationRecoveryTest.Fixture()) {
            f.enqueue();
            f.service.cancelQueuedTransfers();
            waitFor(f.service, () -> f.service.preparing(f.target.id()).get(0).phase == SendPreparationQueue.Phase.DRAFT);
            SendPreparationQueue.Preparation item = f.service.preparing(f.target.id()).get(0);
            Uri image = Uri.fromFile(previewImage(f.service));
            item.names = Collections.singletonList("中文 image.png");
            item.previews = Collections.singletonMap(f.uri, image);
            prepareActivity(f.service);
            try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity a = controller.get();
                a.open(f.target.id());
                waitFor(f.service, () -> a.messages.findViewWithTag("preparation-warning") != null);
                settlePreviews(a, f.service);
                f.service.observers.remove(a);
                SendPreparationCardsUi row = (SendPreparationCardsUi) a.preparationRows.get(item.id);
                View name = row.findViewWithTag("preparation-name");
                row.findViewWithTag("preparation-warning").performClick();
                Dialog menu = row.menu;
                renderMedia(a, image, 1);
                assertSame(row, a.preparationRows.get(item.id));
                assertSame("实际槽位未变时不重建预览", name, row.findViewWithTag("preparation-name"));
                assertTrue(menu.isShowing());
                renderMedia(a, image, 24);
                assertSame(row, a.preparationRows.get(item.id));
                assertEquals(0, field(row, "slots"));
                assertTrue(menu.isShowing());
                assertNull(row.findViewWithTag("preparation-image"));
                menu.getWindow().getDecorView().findViewWithTag("preparation-delete").performClick();
                Dialog confirmation = row.menu;
                renderMedia(a, image, 23);
                assertSame(row, a.preparationRows.get(item.id));
                assertEquals(1, field(row, "slots"));
                assertTrue(confirmation.isShowing());
                settlePreviews(a, f.service);
                assertNotNull(row.findViewWithTag("preparation-image"));
                confirmation.dismiss();

                SendPreparationQueue.Preparation other =
                        new SendPreparationQueue.Preparation(f.service, f.target, "另一批", 1);
                other.uris = Collections.singletonList(f.uri);
                other.phase = SendPreparationQueue.Phase.DRAFT;
                f.service.preparations.preparing.add(other);
                renderMedia(a, image, 0);
                SendPreparationCardsUi moving = (SendPreparationCardsUi) a.preparationRows.get(other.id);
                moving.findViewWithTag("preparation-warning").performClick();
                Dialog movingMenu = moving.menu;
                f.service.preparations.preparing.remove(other);
                f.service.preparations.preparing.add(0, other);
                renderMedia(a, image, 0);
                assertSame(moving, a.messages.getChildAt(0));
                assertTrue("真实列表重排不关闭仍有效的菜单", movingMenu.isShowing());
                f.service.preparations.preparing.remove(other);
                renderMedia(a, image, 0);
                assertFalse(movingMenu.isShowing());

                row.findViewWithTag("preparation-warning").performClick();
                row.menu.getWindow().getDecorView().findViewWithTag("preparation-delete").performClick();
                Dialog stale = row.menu;
                View staleConfirm = stale.getWindow().getDecorView().findViewWithTag("sheet-primary");
                item.phase = SendPreparationQueue.Phase.ACTIVE;
                renderMedia(a, image, 0);
                assertFalse(stale.isShowing());
                staleConfirm.performClick();
                assertEquals(1, count(f.service));
                assertFalse(item.canceled);
                item.phase = SendPreparationQueue.Phase.DRAFT;
                renderMedia(a, image, 0);
                SendPreparationCardsUi current = (SendPreparationCardsUi) a.preparationRows.get(item.id);
                current.findViewWithTag("preparation-warning").performClick();
                current.menu.getWindow().getDecorView().findViewWithTag("preparation-delete").performClick();
                Dialog leaving = current.menu;
                View oldConfirm = leaving.getWindow().getDecorView().findViewWithTag("sheet-primary");
                a.open("");
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                assertFalse(leaving.isShowing());
                a.open(f.target.id());
                waitFor(f.service, () -> a.messages.findViewWithTag("preparation-warning") != null);
                oldConfirm.performClick();
                assertEquals(1, count(f.service));
                SendPreparationCardsUi returned = (SendPreparationCardsUi) a.preparationRows.get(item.id);
                returned.findViewWithTag("preparation-warning").performClick();
                returned.menu.getWindow().getDecorView().findViewWithTag("preparation-delete").performClick();
                Dialog finalConfirmation = returned.menu;
                renderMedia(a, image, 24);
                assertTrue(finalConfirmation.isShowing());
                finalConfirmation.getWindow().getDecorView().findViewWithTag("sheet-primary").performClick();
                assertEquals(0, count(f.service));
            }
        }
    }

    @Test public void emptyMetadataKeepsReadableSourcesAndMarksUnavailableSourcesWithoutThumbnails() throws Exception {
        try (SendPreparationRecoveryTest.Fixture f = new SendPreparationRecoveryTest.Fixture()) {
            EmptyMetadataProvider provider = new EmptyMetadataProvider(previewImage(f.service));
            Uri uri = Uri.parse("content://empty-preview/source.png");
            ProviderInfo info = new ProviderInfo();
            info.authority = uri.getAuthority();
            info.exported = info.grantUriPermissions = true;
            provider.attachInfo(f.service, info);
            org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(info.authority, provider);
            SendPreparationQueue.Preparation item =
                    new SendPreparationQueue.Preparation(f.service, f.target, "图片", 1);
            item.uris = Collections.singletonList(uri);
            item.phase = SendPreparationQueue.Phase.DRAFT;
            f.service.preparations.preparing.add(item);
            prepareActivity(f.service);
            try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity a = controller.get();
                a.open(f.target.id());
                waitFor(f.service, () -> a.messages.findViewWithTag("preparation-warning") != null);
                settlePreviews(a, f.service);
                f.service.observers.remove(a);
                for (boolean emptyCursor : new boolean[]{false, true}) {
                    provider.emptyCursor = emptyCursor;
                    for (boolean readable : new boolean[]{true, false}) {
                        provider.readable = readable;
                        item.previewRevision++;
                        a.messageListUi.renderMessages(Collections.emptyList());
                        settlePreviews(a, f.service);
                        View row = a.preparationRows.get(item.id);
                        assertEquals(!readable, textIn(row).contains("来源不可用，请重新选择"));
                        assertEquals(readable, row.findViewWithTag("preparation-image") != null);
                    }
                }
            }
        }
    }

    @Test public void cancelConfirmationMentionsCommittedInvitationsOnlyForPartialBatches() throws Exception {
        try (SendPreparationRecoveryTest.Fixture f = new SendPreparationRecoveryTest.Fixture()) {
            f.enqueue();
            SendPreparationQueue.Preparation item = f.service.preparing(f.target.id()).get(0);
            Uri image = Uri.fromFile(previewImage(f.service));
            item.uris = java.util.Arrays.asList(f.uri, image);
            item.previews = Collections.singletonMap(f.uri, image);
            item.names = java.util.Arrays.asList("first.png", "last.png");
            prepareActivity(f.service);
            try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity a = controller.get();
                a.open(f.target.id());
                waitFor(f.service, () -> a.messages.findViewWithTag("preparation-cancel") != null);
                settlePreviews(a, f.service);
                f.service.observers.remove(a);
                for (boolean partial : new boolean[]{false, true}) {
                    item.awaitingContinue = partial;
                    item.submitted = partial ? 1 : 0;
                    a.messageListUi.renderMessages(Collections.emptyList());
                    SendPreparationCardsUi row = (SendPreparationCardsUi) a.preparationRows.get(item.id);
                    settlePreviews(a, f.service);
                    View picture = row.findViewWithTag("preparation-image");
                    assertNotNull(picture);
                    assertTrue(((View) picture.getParent()).performLongClick());
                    row.menu.getWindow().getDecorView().findViewWithTag("preparation-delete").performClick();
                    String body = textIn(row.menu.getWindow().getDecorView());
                    assertTrue(body.contains(partial ? "取消剩余" : "取消发送"));
                    assertTrue(body.contains("原文件保留。"));
                    assertEquals(partial, body.contains("已提交的邀请"));
                    row.menu.dismiss();
                }
                item.submitted = 0;
                item.awaitingContinue = false;
            }
        }
    }

    private static void prepareActivity(ChatService service) {
        service.getSharedPreferences("settings", 0).edit()
                .putBoolean("auto_connect", false).putBoolean("connection_enabled", false).commit();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                new ComponentName(service, ChatService.class), service.onBind(new Intent()));
    }

    private static void settlePreviews(MainActivity a, ChatService service) throws Exception {
        service.io.submit(() -> {}).get(3, TimeUnit.SECONDS);
        service.archive.submit(() -> {}).get(3, TimeUnit.SECONDS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        ((ExecutorService) field(a, "fileQueries")).submit(() -> {}).get(3, TimeUnit.SECONDS);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static File previewImage(ChatService service) throws Exception {
        File file = new File(service.getFilesDir(), "draft-preview.png");
        Bitmap image = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
        try (FileOutputStream output = new FileOutputStream(file)) {
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, output));
        } finally {
            image.recycle();
        }
        return file;
    }

    private static void renderMedia(MainActivity a, Uri uri, int count) throws Exception {
        LanNode.Message message = new LanNode.Message();
        message.number = 4242;
        message.text = "";
        message.outgoing = true;
        message.state = "已发送";
        for (int i = 0; i < count; i++) {
            message.files.add(new Protocol.Attachment(i, "image.png", 64, 0));
            a.chatFiles.put(ChatService.fileKey(a.selected, message.number, i, true), uri);
        }
        a.messageListUi.renderMessages(count == 0 ? Collections.emptyList() : Collections.singletonList(message));
        // 缩略图改变高度时 ChatScroll 会延后刷新，等实际列表提交后再检查菜单和槽位。
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        waitFor(a.service, () -> a.deferredChatRows == null && !((ChatScroll) a.scroll).moving());
    }

    private static String textIn(View view) {
        StringBuilder result = new StringBuilder(view instanceof TextView ? ((TextView) view).getText() : "");
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) result.append('\n').append(textIn(group.getChildAt(i)));
        }
        return result.toString();
    }

    private static final class EmptyMetadataProvider extends ContentProvider {
        private final File file;
        volatile boolean emptyCursor, readable = true;

        EmptyMetadataProvider(File file) { this.file = file; }
        @Override public boolean onCreate() { return true; }
        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
            return emptyCursor ? new MatrixCursor(projection) : null;
        }
        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            if (!readable) throw new FileNotFoundException("来源已移除");
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        @Override public String getType(Uri uri) { return "image/png"; }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String where, String[] args) { return 0; }
        @Override public int delete(Uri uri, String where, String[] args) { return 0; }
    }
}
