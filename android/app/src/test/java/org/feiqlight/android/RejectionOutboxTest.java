package org.feiqlight.android;

import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import org.feiqlight.android.core.LanNode;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
public class RejectionOutboxTest {
    @Test public void onlineMixedRefusalKeepsSavedFileAndNotifiesAllSiblings() throws Exception {
        try (SendPreparationRecoveryTest.Fixture fixture = new SendPreparationRecoveryTest.Fixture()) {
            fixture.online();
            SendPreparationRecoveryTest.waitFor(fixture.service, () -> !fixture.remote.peers().isEmpty());
            fixture.service.io.submit(fixture.service::publish).get();
            LanNode.Peer sender = fixture.local.peers().get(0);
            LanNode.Peer recipient = fixture.remote.peers().get(0);
            byte[] content = new byte[]{1, 2, 3};
            List<File> sources = new ArrayList<>();
            for (int index = 0; index < 20; index++) {
                File source = new File(fixture.service.getFilesDir(), "online-refusal-" + index + ".txt");
                Files.write(source.toPath(), content);
                sources.add(source);
            }
            LanNode.Message sent = fixture.remote.sendMessage(recipient, "保留第一件，只拒收后面 19 件", sources);
            SendPreparationRecoveryTest.waitFor(fixture.service, () -> fixture.service.waiting.size() == 20);
            File saved = fixture.service.receivedFile(sender, sent.number, sent.files.get(0));
            Files.createDirectories(saved.toPath().getParent());
            Files.write(saved.toPath(), content);
            fixture.service.reject(sender, sent.number);
            SQLiteDatabase db = fixture.service.store.getReadableDatabase();
            SendPreparationRecoveryTest.waitFor(fixture.service, () ->
                    !fixture.service.receives.rejecting(sender.id(), sent.number, 19)
                    && !fixture.remote.offering(recipient.id(), sent.number, 19)
                    && DatabaseUtils.queryNumEntries(db, "pending_rejections") == 0);
            assertTrue(fixture.remote.offering(recipient.id(), sent.number, 0));
            for (int file = 1; file < 20; file++) {
                assertFalse("未补发第 " + file + " 件拒收", fixture.remote.offering(recipient.id(), sent.number, file));
            }
            assertArrayEquals(content, Files.readAllBytes(saved.toPath()));
            assertEquals("已保存", fixture.service.store.transfer(
                    ChatService.fileKey(sender.id(), sent.number, 0, false)).state);
        }
    }

    @Test public void failedConfirmationKeepsNoticeUntilDatabaseRecovers() throws Exception {
        try (SendPreparationRecoveryTest.Fixture fixture = new SendPreparationRecoveryTest.Fixture()) {
            fixture.online();
            SendPreparationRecoveryTest.waitFor(fixture.service, () -> !fixture.remote.peers().isEmpty());
            LanNode.Peer recipient = fixture.remote.peers().get(0);
            LanNode.Peer sender = fixture.local.peers().get(0);
            File file = new File(fixture.service.getFilesDir(), "refusal.txt");
            Files.write(file.toPath(), new byte[]{1});
            LanNode.Message sent = fixture.remote.sendMessage(recipient, "", java.util.Collections.singletonList(file));
            SendPreparationRecoveryTest.waitFor(fixture.service, () -> fixture.service.waiting.size() == 1);
            SQLiteDatabase db = fixture.service.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_confirmation BEFORE DELETE ON pending_rejections "
                    + "WHEN OLD.packet=" + sent.number + " BEGIN SELECT RAISE(ABORT,'通知清理失败'); END");
            fixture.errors.clear();
            fixture.service.reject(sender, sent.number);
            SendPreparationRecoveryTest.waitFor(fixture.service, () -> !fixture.errors.isEmpty()
                    && !fixture.remote.offering(recipient.id(), sent.number, 0));
            assertEquals(1, DatabaseUtils.queryNumEntries(db, "pending_rejections"));
            db.execSQL("DROP TRIGGER deny_confirmation");
            SendPreparationRecoveryTest.waitFor(fixture.service,
                    () -> DatabaseUtils.queryNumEntries(db, "pending_rejections") == 0);
        }
    }

    @Test public void forgettingTrustCommitsReviewAndReadyNoticesTogether() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        try {
            ChatService service = controller.get();
            service.io.submit(() -> {}).get();
            SQLiteDatabase db = service.store.getWritableDatabase();
            String fingerprint = "b".repeat(64);
            Object[] values = {"1".repeat(32), fingerprint, 18, 0, System.currentTimeMillis() + 60000};
            db.execSQL("INSERT INTO pending_rejections(device,fingerprint,packet,file,expires) VALUES(?,?,?,?,?)", values);
            db.execSQL("INSERT INTO rejection_review(peer,device,fingerprint,packet,file,expires) VALUES(?,?,?,?,?,?)",
                    new Object[]{"device:" + values[0], values[0], values[1], values[2], values[3], values[4]});
            db.execSQL("CREATE TRIGGER deny_notice_delete BEFORE DELETE ON pending_rejections "
                    + "BEGIN SELECT RAISE(ABORT,'通知清理失败'); END");
            assertThrows(SQLiteException.class, () -> RejectionOutbox.forget(service.store, fingerprint));
            assertEquals(1, DatabaseUtils.queryNumEntries(db, "rejection_review"));
            assertEquals(1, DatabaseUtils.queryNumEntries(db, "pending_rejections"));
            db.execSQL("DROP TRIGGER deny_notice_delete");
            RejectionOutbox.forget(service.store, fingerprint);
            assertEquals(0, DatabaseUtils.queryNumEntries(db, "rejection_review"));
            assertEquals(0, DatabaseUtils.queryNumEntries(db, "pending_rejections"));
        } finally { controller.destroy(); }
    }
}
