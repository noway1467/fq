package org.feiqlight.android;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.os.Looper;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public class FileTaskIndexTest {
    private static LanNode.Message message(long packet, int files) {
        LanNode.Message row = new LanNode.Message();
        row.number = packet; row.time = 100; row.text = "附件"; row.state = "已收到";
        for (int i = 0; i < files; i++) row.files.add(new Protocol.Attachment(i, "附件 " + i + ".bin", i, 1));
        return row;
    }

    @Test public void upgrade12FindsOldInvitationsAndKeepsRetryCodesAcrossReopen() {
        Context context = RuntimeEnvironment.getApplication();
        String peer = "device:old";
        String key = ChatService.fileKey(peer, 17, 1, false);
        try (SQLiteDatabase db = context.openOrCreateDatabase("chat.db", 0, null)) {
            db.execSQL("CREATE TABLE messages(id INTEGER PRIMARY KEY,peer TEXT,packet INTEGER,outgoing INTEGER,time INTEGER,"
                    + "text TEXT,state TEXT,files TEXT,local_files TEXT,reply_packet INTEGER,reply_outgoing INTEGER,reply_sender TEXT,"
                    + "reply_preview TEXT,text_recipient TEXT)");
            db.execSQL("CREATE TABLE transfer_states(task TEXT PRIMARY KEY,peer TEXT,packet INTEGER,"
                    + "percent INTEGER,state TEXT,time INTEGER)");
            db.execSQL("CREATE TABLE incoming_cancellations(id INTEGER PRIMARY KEY,token TEXT)");
            db.execSQL("CREATE TABLE deleted_messages(peer TEXT,packet INTEGER,outgoing INTEGER)");
            db.execSQL("CREATE TABLE deleted_attachments(peer TEXT,packet INTEGER,outgoing INTEGER,file_id INTEGER)");
            db.execSQL("INSERT INTO messages(peer,packet,outgoing,time,text,state,files) VALUES(?,17,0,10,'mixed','已收到',?)",
                    new Object[]{peer, Protocol.files(message(17, 3).files)});
            db.execSQL("INSERT INTO messages(peer,packet,outgoing,time,text,state,files) VALUES(?,19,1,30,'old','发送失败','')",
                    new Object[]{peer});
            db.execSQL("INSERT INTO transfer_states VALUES(?,?,17,31,'连接中 · 点击取消',10)", new Object[]{key, peer});
            db.execSQL("INSERT INTO transfer_states VALUES(?,?,17,100,'已保存',11)",
                    new Object[]{ChatService.fileKey(peer, 17, 2, false), peer});
            db.setVersion(12);
        }
        try (ChatStore store = new ChatStore(context)) {
            assertEquals(16, store.getWritableDatabase().getVersion());
            assertEquals(0, android.database.DatabaseUtils.queryNumEntries(
                    store.getReadableDatabase(), "preparation_drafts"));
            assertEquals(1, store.taskIndex.retry(peer, false).size());
            assertEquals(1, store.taskIndex.retry(peer, false).get(0).file.id);
            assertEquals(2, store.taskIndex.retry(peer, true).size());
            assertTrue(store.taskIndex.retry("another-peer", true).isEmpty());
            assertEquals(19, store.unconfirmedOutgoingMessages(peer, 2).get(0).number);
            assertTrue(store.transfer(key, peer, 17, 31, "Waiting for network", false, ReceiveRetry.INTERRUPTED));
            assertTrue(store.changeTextState(peer, 19, "发送失败", "Try again later", SendRetry.RETRYABLE));
        }
        try (ChatStore store = new ChatStore(context)) {
            assertEquals("Waiting for network", store.taskIndex.retry(peer, false).get(0).savedProgress.state);
            assertTrue(store.unconfirmedOutgoingMessages(peer, 1).get(0).canRetry());
            assertTrue(store.transfer(key, peer, 17, 31, "接收失败", false, ReceiveRetry.STOPPED));
            assertTrue(store.taskIndex.retry(peer, false).isEmpty());
            assertEquals(0, store.taskIndex.retry(peer, true).get(0).file.id);
        }
    }

    @Test public void brokenDraftsDoNotBlockStartupRecovery() throws Exception {
        LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:31234"), "test", "host", "设备", "");
        String key = ChatService.fileKey(peer.id(), 17, 0, false);
        try (ChatStore store = new ChatStore(RuntimeEnvironment.getApplication())) {
            store.peer(peer);
            store.incomingCancellation(peer.id() + ":18");
            assertTrue(store.transfer(key, peer.id(), 17, 100, "已保存"));
            SQLiteDatabase db = store.getWritableDatabase();
            String insert = "INSERT INTO preparation_drafts(id,peer,payload) VALUES(?,?,?)";
            String valid = "{\"endpoint\":\"127.0.0.1:31234\",\"title\":\"草稿\",\"tree\":null,"
                    + "\"uris\":[\"content://fixture/file.txt\"]}";
            db.execSQL(insert, new Object[]{"first", peer.id(), valid});
            db.execSQL(insert, new Object[]{"missing", peer.id(), "{}"});
            db.execSQL(insert, new Object[]{"address", peer.id(), valid.replace("127.0.0.1", "invalid")});
            db.execSQL(insert, new Object[]{"last", peer.id(), valid});
        }
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class);
        ChatService service = controller.get();
        List<String> errors = new ArrayList<>();
        service.observe(new ChatService.Observer() {
            public void changed() { }
            public void error(String text) { errors.add(text); }
        });
        controller.create();
        try {
            service.io.submit(() -> {}).get(5, TimeUnit.SECONDS);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            List<SendPreparationQueue.Preparation> drafts = service.preparing(peer.id());
            assertEquals(2, drafts.size());
            assertEquals("first", drafts.get(0).id);
            assertEquals("last", drafts.get(1).id);
            assertNull(drafts.get(0).tree);
            assertEquals(4, android.database.DatabaseUtils.queryNumEntries(
                    service.store.getReadableDatabase(), "preparation_drafts"));
            assertEquals(1, errors.size());
            assertTrue(errors.get(0).contains("草稿"));
            assertTrue(service.incomingOfferCanceled(peer.id(), 18));
            assertEquals("已保存", service.fileProgress.get(key).state);
            assertEquals(peer.id(), service.conversations().get(0).peer.id());
            assertEquals(0, service.queuedTransfers());
        } finally {
            controller.destroy();
        }
    }

    @Test public void indexFailureRollsBackMessageAndSeekSurvivesEarlierSiblingDeletion() throws Exception {
        try (ChatStore store = new ChatStore(RuntimeEnvironment.getApplication())) {
            LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint("127.0.0.1:31234"), "index", "test", "设备", "");
            LanNode.Message batch = message(81, 57);
            SQLiteDatabase db = store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_index BEFORE INSERT ON attachment_tasks WHEN NEW.file_id=3 "
                    + "BEGIN SELECT RAISE(ABORT,'附件索引写入失败'); END");
            try { store.message(peer, batch, false, false); fail("写入应失败"); } catch (SQLiteException expected) {
                assertTrue(expected.getMessage().contains("附件索引写入失败"));
            }
            assertNull(store.findMessage(peer.id(), 81, false));
            assertTrue(store.taskIndex.page(null, null, 50).isEmpty());
            db.execSQL("DROP TRIGGER deny_index");
            assertTrue(store.message(peer, batch, false, false));
            List<ChatStore.FileTask> first = store.taskIndex.page(null, null, 50);
            assertEquals(50, first.size());
            store.deleteAttachmentRecord(peer.id(), 81, false, 0);
            store.message(peer, message(82, 2), false, false);
            List<ChatStore.FileTask> tail = store.taskIndex.page(null, new TaskPageQuery.Key(first.get(49)), 50);
            assertEquals(7, tail.size());
            assertEquals(50, tail.get(0).file.id);
            store.deleteMessages(peer.id(), Collections.singletonList(batch));
            assertEquals(2, store.fileTasks().size());
        }
    }
}
