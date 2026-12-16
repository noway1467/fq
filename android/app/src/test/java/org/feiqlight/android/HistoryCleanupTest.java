package org.feiqlight.android;

import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import java.net.InetSocketAddress;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.SendRetry;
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
}
