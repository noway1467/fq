package org.feiqlight.android;

import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import java.net.InetSocketAddress;
import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.SendRetry;
import org.feiqlight.android.core.ReceiveRetry;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class HistoryCleanupTest {
    private ServiceController<ChatService> controller;
    private ChatService service;

    @Before public void start() {
        controller = Robolectric.buildService(ChatService.class).create();
        service = controller.get();
    }

    @After public void stop() {
        controller.destroy();
    }

    private LanNode.Message insert(String id, long number, boolean outgoing, String state) {
        LanNode.Peer peer = new LanNode.Peer(new InetSocketAddress("127.0.0.1", 2425), id, "local", id, "测试");
        peer.conversationId = id;
        service.store.peer(peer);
        LanNode.Message row = new LanNode.Message();
        row.number = number;
        row.time = number * 1000L;
        row.text = "消息 " + number;
        row.outgoing = outgoing;
        row.state = state;
        if (outgoing) {
            row.textRecipient = id + "/" + "a".repeat(64);
            SendRetry.legacy(state).set(row, state);
        } else if (id.equals("files")) {
            Protocol.Attachment file = new Protocol.Attachment(1, "待接收.bin", 10, 1);
            file.sha256 = "b".repeat(64);
            row.files.add(file);
        }
        assertTrue(service.store.message(peer, row, false, true));
        return row;
    }

    @Test public void offlineTextSurvivesCleanupWhileStoppedTextIsRemoved() {
        insert("text", 11, true, LanNode.Message.WAITING_TEXT);
        insert("text", 12, true, LanNode.Message.STOPPED_TEXT);
        HistoryCleanup.Preview preview = HistoryCleanup.preview(service, service.store, null, "");
        int deleted = HistoryCleanup.deleteMatchedRecords(service, preview);
        try (ChatStore cold = new ChatStore(service)) {
            LanNode.Message waiting = cold.findMessage("text", 11, true);
            assertNotNull("清理误删离线待发文字", waiting);
            assertTrue(TextOutbox.canStop(waiting));
            assertNull(cold.findMessage("text", 12, true));
            assertEquals(1, preview.protectedBusyRecords);
            assertEquals(1, deleted);
        }
    }

    @Test public void unsavedInvitationWithoutProgressSurvivesPartialBatchCleanup() {
        insert("files", 21, false, "已收到");
        insert("files", 22, false, "已拒绝");
        try (ChatStore cold = new ChatStore(service)) {
            HistoryCleanup.Preview preview = HistoryCleanup.preview(service, cold, null, "");
            int deleted = HistoryCleanup.deleteMatchedRecords(service, preview);
            assertNotNull("未开始的邀请被误删", cold.incomingFile("files", 21, 1));
            assertNull(cold.findMessage("files", 22, false));
            assertEquals(1, preview.protectedBusyRecords);
            assertEquals(1, deleted);
        }
    }

    @Test public void laterWriteFailureStillPublishesCommittedConversation() {
        insert("first", 31, false, "已收到");
        insert("second", 32, false, "已收到");
        service.publish();
        Shadows.shadowOf(service.main.getLooper()).idle();
        HistoryCleanup.Preview preview = HistoryCleanup.preview(service, service.store, null, "");
        String first = preview.deletableByPeer.keySet().iterator().next();
        String second = first.equals("first") ? "second" : "first";
        SQLiteDatabase db = service.store.getWritableDatabase();
        db.execSQL("CREATE TRIGGER block_second BEFORE DELETE ON messages WHEN OLD.peer='" + second +
                "' BEGIN SELECT RAISE(ABORT,'模拟第二个联系人写入失败'); END");
        try {
            HistoryCleanup.deleteMatchedRecords(service, preview);
            fail("应报告第二个联系人写入失败");
        } catch (SQLiteException expected) {
            assertTrue(expected.getMessage().contains("模拟第二个联系人写入失败"));
        } finally {
            db.execSQL("DROP TRIGGER block_second");
        }
        Shadows.shadowOf(service.main.getLooper()).idle();
        assertTrue(service.store.allMessagesForPeer(first).isEmpty());
        assertEquals(1, service.store.allMessagesForPeer(second).size());
        assertFalse("已删除的会话仍显示旧预览", service.conversations.stream()
                .anyMatch(item -> item.peer.id().equals(first) && item.time > 0));
        assertEquals(1, HistoryCleanup.deleteMatchedRecords(service, preview));
        assertTrue(service.store.allMessagesForPeer(second).isEmpty());
    }

    @Test public void dateFilterPreservesUnknownTime() {
        LanNode.Message unknown = insert("undated", 0, false, "已收到");
        HistoryCleanup.Filter filter = new HistoryCleanup.Filter();
        filter.beforeMillis = System.currentTimeMillis();
        assertFalse(filter.matches(unknown));
        assertEquals(0, HistoryCleanup.preview(service, service.store, filter, "").deletableRecordCount);
        assertTrue(new HistoryCleanup.Filter().matches(unknown));
    }

    @Test public void pausedDeletionKeepsPartialsAndCachesUntilCommitThenRemovesThem() throws Exception {
        LanNode.Message incoming = insert("files", 41, false, "已暂停");
        LanNode.Message outgoing = insert("files", 42, true, "发送失败");
        LanNode.Peer peer = service.store.findPeer("files");
        outgoing.files.add(incoming.files.get(0));
        outgoing.textRecipient = null;
        service.store.message(peer, outgoing, true, true);
        String incomingKey = ChatService.fileKey("files", 41, 1, false);
        String outgoingKey = ChatService.fileKey("files", 42, 1, true);
        service.store.transfer(incomingKey, "files", 41, 30, "已暂停", false, ReceiveRetry.STOPPED);
        service.fileProgress.put(incomingKey, new ChatService.FileProgress(30, "已暂停", null));
        service.replayProgress.put(incomingKey, new ChatService.FileProgress(30, "已暂停", null));
        service.outgoingExists.put(outgoingKey, true);
        service.receivedBefore.add(incomingKey);
        service.retrying.put("files/42", new Object());
        File target = service.receivedFile(peer, 41, incoming.files.get(0));
        File partial = LanNode.partialFile(peer, 41, incoming.files.get(0), target);
        Files.write(partial.toPath(), new byte[]{3, 1, 4});
        AtomicInteger notices = new AtomicInteger();
        service.observe(new ChatService.Observer() {
            @Override public void changed() { }
            @Override public void error(String text) { }
            @Override public void transfersChanged() { notices.incrementAndGet(); }
        });
        HistoryCleanup.Preview preview = HistoryCleanup.preview(service, service.store, null, "");
        assertEquals(2, preview.deletableRecordCount);
        SQLiteDatabase db = service.store.getWritableDatabase();
        db.execSQL("CREATE TRIGGER deny_cleanup BEFORE DELETE ON messages "
                + "BEGIN SELECT RAISE(ABORT,'模拟清理写失败'); END");
        try {
            assertThrows(SQLiteException.class, () -> HistoryCleanup.deleteMatchedRecords(service, preview));
            assertTrue(partial.isFile());
            assertTrue(service.fileProgress.containsKey(incomingKey));
            assertTrue(service.outgoingExists.containsKey(outgoingKey));
            assertTrue(service.retrying.containsKey("files/42"));
            assertEquals(0, notices.get());
        } finally {
            db.execSQL("DROP TRIGGER deny_cleanup");
        }
        assertEquals(2, HistoryCleanup.deleteMatchedRecords(service, preview));
        Shadows.shadowOf(service.main.getLooper()).idle();
        assertFalse(partial.exists());
        assertFalse(service.fileProgress.containsKey(incomingKey));
        assertFalse(service.replayProgress.containsKey(incomingKey));
        assertFalse(service.outgoingExists.containsKey(outgoingKey));
        assertFalse(service.receivedBefore.contains(incomingKey));
        assertFalse(service.retrying.containsKey("files/42"));
        assertTrue(notices.get() > 0);
    }
}
