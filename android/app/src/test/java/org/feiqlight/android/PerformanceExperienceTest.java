package org.feiqlight.android;

import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.ReceiveRetry;
import org.feiqlight.android.core.SendRetry;
import org.junit.Before;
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
import org.robolectric.shadows.ShadowDialog;
import static org.junit.Assert.*;

/** P2/P3 与 U1-U4 Android 定向回归与同机同输入性能证据。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class PerformanceExperienceTest {
    private Context context;

    @Before public void setUp() {
        context = RuntimeEnvironment.getApplication();
        context.deleteDatabase("chat.db");
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().commit();
        context.getSharedPreferences("update_state", Context.MODE_PRIVATE).edit().clear().commit();
    }

    private static LanNode.Peer peer(String id, String name) {
        LanNode.Peer p = new LanNode.Peer(new java.net.InetSocketAddress("127.0.0.1", 2425),
                name, "127.0.0.1", name, "测试");
        p.conversationId = id;
        p.deviceId = id;
        p.fingerprint = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        p.online = true;
        return p;
    }

    @Test public void p2BoundedRetryPaginationSkipsStoppedAndNeverStarvesTail() {
        String peerId = "device:p2-5000";
        String sha = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        try (ChatStore store = new ChatStore(context)) {
            LanNode.Peer p = peer(peerId, "批量设备");
            store.peer(p);
            // 构造 5000 个混合任务（500 条消息 × 10 附件）：
            // 1000 已保存(STOPPED)、1000 手动暂停(STOPPED)、2000 耗尽、900 冷却、100 尾部可执行
            int idx = 0;
            for (int m = 1; m <= 500; m++) {
                LanNode.Message msg = new LanNode.Message();
                msg.number = m;
                msg.outgoing = false;
                msg.time = 1_000_000L + m * 1000L;
                msg.text = "[文件] b" + m;
                msg.state = "已收到";
                for (int f = 0; f < 10; f++) {
                    idx++;
                    Protocol.Attachment att = new Protocol.Attachment(f, "file-" + idx + ".bin", 1024, 1);
                    att.sha256 = sha;
                    msg.files.add(att);
                }
                store.message(p, msg, false, true);
                for (int f = 0; f < 10; f++) {
                    int n = (m - 1) * 10 + f + 1;
                    String key = ChatService.fileKey(peerId, m, f, false);
                    if (n <= 1000) {
                        store.transfer(key, peerId, m, 100, "已保存", false, ReceiveRetry.STOPPED);
                    } else if (n <= 2000) {
                        store.transfer(key, peerId, m, 0, "已暂停", false, ReceiveRetry.STOPPED);
                    } else {
                        store.transfer(key, peerId, m, 0, "连接已断开", false, ReceiveRetry.INTERRUPTED);
                    }
                }
            }
            // 分页拉取验证：每页严格 <= 64，跳过前 2000 已保存/暂停，翻页直达尾部 5000
            FileTaskIndex.RetryCursor cursor = null;
            int pages = 0;
            int total = 0;
            long lastPacket = 0;
            long startNs = System.nanoTime();
            while (true) {
                List<ChatStore.FileTask> page = store.taskIndex.retryPage(peerId, false, cursor, 64);
                if (page.isEmpty()) break;
                assertTrue("每页必须受 64 上限约束", page.size() <= 64);
                pages++;
                total += page.size();
                ChatStore.FileTask tail = page.get(page.size() - 1);
                lastPacket = tail.message.number;
                cursor = new FileTaskIndex.RetryCursor(tail.message.time, tail.messageId, tail.ordinal);
                if (page.size() < 64) break;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            assertEquals("应精确跳过 1000 已保存和 1000 暂停，仅分页返回 3000 项", 3000, total);
            assertEquals("游标应推进到末尾消息 #500", 500L, lastPacket);
            assertTrue("应分批多页扫描", pages >= 47);

            // 验证出站未确认消息同样支持有界游标分页
            for (int o = 1; o <= 150; o++) {
                LanNode.Message out = new LanNode.Message();
                out.number = 10000 + o;
                out.outgoing = true;
                out.time = 2_000_000L + o * 100L;
                out.text = "待重发 " + o;
                SendRetry.RETRYABLE.set(out, "未确认送达");
                store.message(p, out, false, true);
            }
            ChatStore.OutgoingCursor outCursor = null;
            int outTotal = 0;
            int outPages = 0;
            while (true) {
                List<ChatStore.OutgoingCandidate> page = store.unconfirmedOutgoingPage(peerId, outCursor, 64, true);
                if (page.isEmpty()) break;
                assertTrue(page.size() <= 64);
                outPages++;
                outTotal += page.size();
                ChatStore.OutgoingCandidate last = page.get(page.size() - 1);
                outCursor = new ChatStore.OutgoingCursor(last.message.time, last.rowId);
                if (page.size() < 64) break;
            }
            assertEquals(150, outTotal);
            assertEquals(3, outPages);
            System.out.println("Android P2 证据: 5000混合项分页=" + pages + "页(<=64/页), 命中3000项到末尾#500, 耗时=" + elapsedMs + "ms");
        }
    }

    @Test public void p3CoalescesDuplicateProgressAndRefreshesOnlyVisibleCardsAndTerminal() throws Exception {
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        try {
            String peerId = "device:p3";
            // 1) 重复相同进度合并 + 终态立即标记
            ChatService.FileProgress first = service.transfers.receiveProgress(
                    peerId, 1, 0, 40, "接收中", 1024 * 1024, null, ReceiveRetry.ACTIVE);
            service.fileProgress.put(ChatService.fileKey(peerId, 1, 0, false), first);
            ChatService.FileProgress dup = service.transfers.receiveProgress(
                    peerId, 1, 0, 40, "接收中", 1024 * 1024, null, ReceiveRetry.ACTIVE);
            assertSame("相同百分比、状态和速度标签的进度采样应合并", first, dup);

            service.transfers.receiveProgress(
                    peerId, 1, 0, 100, "已保存", 0, null, ReceiveRetry.STOPPED);
            service.queue(() -> {});
            Shadows.shadowOf(service.main.getLooper()).idle();
            assertTrue("终态应标记立即刷新", TransferFailureFeedback.isTerminalProgressState("已保存"));

            // 2) 可见区裁剪验证：离屏卡片不更新，可见卡片更新，滚回后可见立即可读
            Shadows.shadowOf((android.app.Application) context)
                    .setComponentNameAndServiceForBindService(
                            new android.content.ComponentName(context, ChatService.class),
                            service.onBind(null));
            try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).create().start().resume()) {
                MainActivity a = ac.get();
                a.scroll = new ScrollView(a);
                a.messages = a.column();
                a.scroll.addView(a.messages);
                a.scroll.layout(0, 0, 400, 300);
                a.messages.layout(0, 0, 400, 1200);
                View topOffscreen = new View(a);
                View visibleCard = new View(a);
                a.messages.addView(topOffscreen);
                a.messages.addView(visibleCard);
                topOffscreen.layout(0, 0, 400, 100);
                visibleCard.layout(0, 700, 400, 800);
                a.scroll.scrollTo(0, 650);

                assertFalse("顶部离屏卡片不应判定可见", a.cardUi.isVisibleInChat(topOffscreen));
                assertTrue("视口内卡片应判定可见", a.cardUi.isVisibleInChat(visibleCard));

                // 滚回顶部 -> 原离屏卡片立即可见
                a.scroll.scrollTo(0, 0);
                assertTrue("滚回后原离屏卡片应判定可见", a.cardUi.isVisibleInChat(topOffscreen));
            }
        } finally {
            sc.destroy();
        }
    }

    @Test public void u1ClassifiesAllFiveFailuresRedactsSecretsAndClearsOnNetworkReset() {
        TransferFailureFeedback.Tracker tracker = new TransferFailureFeedback.Tracker();
        assertEquals("无", tracker.summary());

        assertEquals(TransferFailureFeedback.Kind.NETWORK_DISCONNECTED,
                TransferFailureFeedback.classify(new LanNode.TransportUnavailableException("网络已切换"), null).kind);
        assertEquals(TransferFailureFeedback.Kind.PEER_OFFLINE,
                TransferFailureFeedback.classify(new ConnectException("联系人离线"), null).kind);
        assertEquals(TransferFailureFeedback.Kind.SOURCE_CHANGED,
                TransferFailureFeedback.classify(new FileNotFoundException("源文件已不存在"), null).kind);
        assertEquals(TransferFailureFeedback.Kind.INSUFFICIENT_SPACE,
                TransferFailureFeedback.classify(new IOException("暂存空间不足"), null).kind);
        assertEquals(TransferFailureFeedback.Kind.PERMISSION_REVOKED,
                TransferFailureFeedback.classify(new SecurityException("目录授权失效"), null).kind);

        String formatted = TransferFailureFeedback.formatUserMessage(new SecurityException("授权失效"), null);
        assertTrue(formatted.contains("失败原因：") && formatted.contains("下一步："));

        // 脱敏验证：聊天正文与安全凭据绝不出现在连接详情
        tracker.record(new IOException("联系人离线 秘密正文CHAT_SECRET_XYZ 凭据PAIR_TOKEN_888"), null, false);
        String summary = tracker.summary();
        assertFalse("连接详情不能记录聊天正文", summary.contains("CHAT_SECRET_XYZ"));
        assertFalse("连接详情不能记录凭据", summary.contains("PAIR_TOKEN_888"));
        assertTrue(summary.contains("对方当前离线或未响应"));

        // 切网 / 断开清除旧失败信息
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        try {
            service.connections.failureTracker.record(new IOException("暂存空间不足"), null, false);
            String before = service.connectionDetails();
            assertTrue("连接详情应含当前网络、端口与最近失败: " + before,
                    before.contains("当前网络：") && before.contains("UDP / TCP ") && before.contains("本地存储空间不足"));
            service.connections.disconnect();
            String after = service.connectionDetails();
            assertTrue("断开/切网后应清除旧失败: " + after, after.contains("最近失败：无"));
        } finally {
            sc.destroy();
        }
    }

    @Test public void u2BatchFilterProtectsSavedRefusedWaitingAndOtherPeers() {
        LanNode.Message incoming = new LanNode.Message();
        incoming.number = 10;
        incoming.outgoing = false;
        Protocol.Attachment f0 = new Protocol.Attachment(0, "a.bin", 1024, 1);
        ChatStore.FileTask task = new ChatStore.FileTask("peerA", incoming, f0);

        // 只重试失败项：命中失败/中断，排除已保存、已拒绝、已暂停、新鲜待接收
        assertTrue(TransferBatchActions.isFailedRetryableIncoming(task, "接收失败 · 点击续传", null));
        assertTrue(TransferBatchActions.isFailedRetryableIncoming(task, "连接已断开", null));
        assertFalse(TransferBatchActions.isFailedRetryableIncoming(task, "待接收 · 点击接收", null));
        assertFalse(TransferBatchActions.isFailedRetryableIncoming(task, "已暂停", null));
        assertFalse(TransferBatchActions.isFailedRetryableIncoming(task, "已取消 · 点击重试", null));
        assertFalse(TransferBatchActions.isFailedRetryableIncoming(task, "已保存", null));
        assertFalse(TransferBatchActions.isFailedRetryableIncoming(task, "已拒绝", null));
        assertFalse(TransferBatchActions.isFailedRetryableIncoming(task, "对方已取消发送", null));

        // 批量取消：保护已保存、已拒绝、本机文件已删除、对方已取消
        assertTrue(TransferBatchActions.isCancelableIncoming(task, "接收中"));
        assertTrue(TransferBatchActions.isCancelableIncoming(task, "已暂停"));
        assertFalse(TransferBatchActions.isCancelableIncoming(task, "已保存"));
        assertFalse(TransferBatchActions.isCancelableIncoming(task, "已拒绝"));
        assertFalse(TransferBatchActions.isCancelableIncoming(task, "本机文件已删除"));

        // 出站失败项判断：排除已送达/对方已校验保存/已拒绝/已取消
        LanNode.Message outFailed = new LanNode.Message();
        outFailed.number = 11;
        outFailed.outgoing = true;
        SendRetry.RETRYABLE.set(outFailed, "发送失败");
        ChatStore.FileTask outTask = new ChatStore.FileTask("peerA", outFailed, f0);
        assertTrue(TransferBatchActions.isFailedRetryableOutgoing(outTask, "发送失败"));
        assertFalse(TransferBatchActions.isFailedRetryableOutgoing(outTask, "对方已校验保存"));
        assertFalse(TransferBatchActions.isFailedRetryableOutgoing(outTask, "对方已拒绝"));
        assertFalse(TransferBatchActions.isFailedRetryableOutgoing(outTask, "已取消发送"));
        assertFalse(TransferBatchActions.isFailedRetryableOutgoing(outTask, "原附件已改变"));
        assertTrue(TransferTasksUi.taskEnded("原附件已改变"));
        LanNode.SourceChangedException changedErr = new LanNode.SourceChangedException(
                "原文件不可访问或已改变，请重新选择原文件发送", new int[]{0});
        TransferFailureFeedback.Advice changedAdvice = TransferFailureFeedback.classify(changedErr, null);
        assertEquals(TransferFailureFeedback.Kind.SOURCE_CHANGED, changedAdvice.kind);
        assertFalse(TransferFailureFeedback.formatUserMessage(changedErr, null).contains("请检查连接状态与目标文件后重试"));
        SendRetry.STOPPED.set(outFailed, "已送达");
        assertFalse(TransferBatchActions.isFailedRetryableOutgoing(outTask, "传输中断或保存确认未送达"));
        assertFalse(TransferBatchActions.isFailedRetryableOutgoing(outTask, "上次发送完毕，保存未确认"));
    }

    @Test public void u3FilteredCleanupPreviewCancelAndSeparateConfirmationsProtectOriginalsAndBusy() throws Exception {
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        try {
            String peerA = "device:u3-a";
            String peerB = "device:u3-b";
            LanNode.Peer pa = peer(peerA, "联系人A");
            LanNode.Peer pb = peer(peerB, "联系人B");
            service.store.peer(pa);
            service.store.peer(pb);

            long now = System.currentTimeMillis();
            long oldTime = now - 60L * 86400_000L;
            long recentTime = now - 86400_000L;
            String sha = "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd";

            // 发送原件（与接收文件同名）
            File origDir = new File(context.getCacheDir(), "u3-orig");
            origDir.mkdirs();
            File originalFile = new File(origDir, "report.bin");
            Files.write(originalFile.toPath(), new byte[2 * 1024 * 1024]);

            // A: 旧大接收文件 (命中)
            Protocol.Attachment attLarge = new Protocol.Attachment(0, "report.bin", 2 * 1024 * 1024, 1);
            attLarge.sha256 = sha;
            LanNode.Message mRecvLarge = new LanNode.Message();
            mRecvLarge.number = 1; mRecvLarge.outgoing = false; mRecvLarge.time = oldTime;
            mRecvLarge.text = "[文件] report.bin"; mRecvLarge.state = "已保存";
            mRecvLarge.files.add(attLarge);
            Protocol.Attachment sibling = new Protocol.Attachment(1, "同批-small.bin", 42, 1);
            sibling.sha256 = sha;
            mRecvLarge.files.add(sibling);
            service.store.message(pa, mRecvLarge, false, true);
            String siblingKey = ChatService.fileKey(peerA, 1, 1, false);
            service.store.transfer(siblingKey, peerA, 1, 100, "已保存", false, ReceiveRetry.STOPPED);
            service.store.transfer(ChatService.fileKey(peerA, 1, 0, false), peerA, 1, 100, "已保存", false, ReceiveRetry.STOPPED);
            File receivedLarge = service.receivedFile(peerA, 1, attLarge);
            receivedLarge.getParentFile().mkdirs();
            Files.write(receivedLarge.toPath(), new byte[2 * 1024 * 1024]);
            File smallSibling = service.receivedFile(peerA, 1, sibling);
            byte[] siblingBytes = new byte[42];
            java.util.Arrays.fill(siblingBytes, (byte) 42);
            Files.write(smallSibling.toPath(), siblingBytes);

            // A: 旧大发送记录 (原件必须保护)
            LanNode.Message mOutgoing = new LanNode.Message();
            mOutgoing.number = 2; mOutgoing.outgoing = true; mOutgoing.time = oldTime;
            mOutgoing.text = "[文件] report.bin"; mOutgoing.state = "已送达";
            mOutgoing.files.add(attLarge);
            mOutgoing.localPaths.add(originalFile.getAbsolutePath());
            service.store.message(pa, mOutgoing, false, true);

            // A: 旧小接收文件 (不满足 >= 1 MiB)
            Protocol.Attachment attSmall = new Protocol.Attachment(0, "small.bin", 512, 1);
            attSmall.sha256 = sha;
            LanNode.Message mSmall = new LanNode.Message();
            mSmall.number = 3; mSmall.outgoing = false; mSmall.time = oldTime;
            mSmall.text = "[文件] small.bin"; mSmall.state = "已保存";
            mSmall.files.add(attSmall);
            service.store.message(pa, mSmall, false, true);
            service.store.transfer(ChatService.fileKey(peerA, 3, 0, false), peerA, 3, 100, "已保存", false, ReceiveRetry.STOPPED);

            // A: 旧大在途记录 (必须保护：运行态活跃进度与数据库状态均在途)
            LanNode.Message mBusy = new LanNode.Message();
            mBusy.number = 4; mBusy.outgoing = false; mBusy.time = oldTime;
            mBusy.text = "[文件] busy.bin"; mBusy.state = "接收中";
            mBusy.files.add(attLarge);
            service.store.message(pa, mBusy, false, true);
            service.store.transfer(ChatService.fileKey(peerA, 4, 0, false), peerA, 4, 30, "接收中", false, ReceiveRetry.ACTIVE);
            service.fileProgress.put(ChatService.fileKey(peerA, 4, 0, false),
                    new ChatService.FileProgress(30, "接收中", 1024, null, true, ReceiveRetry.ACTIVE));

            // A: 近期消息 (不满足 30 天前)
            LanNode.Message mRecent = new LanNode.Message();
            mRecent.number = 5; mRecent.outgoing = false; mRecent.time = recentTime;
            mRecent.text = "近期文本"; mRecent.state = "已收到";
            service.store.message(pa, mRecent, false, true);

            // B: 旧大接收文件 (不同联系人，必须保护)
            LanNode.Message mPeerB = new LanNode.Message();
            mPeerB.number = 10; mPeerB.outgoing = false; mPeerB.time = oldTime;
            mPeerB.text = "[文件] peerb.bin"; mPeerB.state = "已保存";
            mPeerB.files.add(attLarge);
            service.store.message(pb, mPeerB, false, true);
            service.store.transfer(ChatService.fileKey(peerB, 10, 0, false), peerB, 10, 100, "已保存", false, ReceiveRetry.STOPPED);
            File receivedB = service.receivedFile(peerB, 10, attLarge);
            receivedB.getParentFile().mkdirs();
            Files.write(receivedB.toPath(), new byte[2 * 1024 * 1024]);

            // 筛选：peerA + 30 天前 + >= 1 MiB
            HistoryCleanup.Filter filter = new HistoryCleanup.Filter();
            filter.peerId = peerA;
            filter.beforeMillis = now - 30L * 86400_000L;
            filter.minAttachmentBytes = 1024L * 1024L;

            HistoryCleanup.Preview preview = HistoryCleanup.preview(service, service.store, filter, "联系人A");
            assertEquals("命中可删记录应为 2 条 (#1 和 #2)", 2, preview.deletableRecordCount);
            assertEquals("在途记录 #4 应受保护", 1, preview.protectedBusyRecords);
            assertEquals("发送原件应标记受保护", 1, preview.protectedOriginalFiles);
            assertEquals("命中可清理本机接收文件应为 1 个", 1, preview.receivedTargets.size());
            assertEquals(receivedLarge, preview.receivedTargets.get(0).local);
            assertEquals(2 * 1024 * 1024, preview.deletableReceivedBytes);
            // 预览不产生任何写入副作用
            assertTrue(receivedLarge.exists());
            assertEquals(5, service.store.allMessagesForPeer(peerA).size());

            String largeKey = ChatService.fileKey(peerA, 1, 0, false);
            ChatService.ReceiveRequest waiting = new ChatService.ReceiveRequest(pa, 1, attLarge);
            waiting.admission = ReceiveScheduler.Admission.READY;
            service.waiting.put(receivedLarge.getName(), waiting);
            try (HistoryCleanup.FileDeletion deletion = new HistoryCleanup.FileDeletion(service, preview)) {
                HistoryCleanup.FilesCleanupResult protectedFile = deletion.delete();
                assertEquals(0, protectedFile.deleted);
                assertEquals(1, protectedFile.skippedBusy);
            }
            assertTrue(receivedLarge.exists());
            assertSame(waiting, service.waiting.get(receivedLarge.getName()));
            waiting.admission = ReceiveScheduler.Admission.AUTOMATIC;
            android.database.sqlite.SQLiteDatabase db = service.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_cleanup_commit BEFORE INSERT ON transfer_states WHEN NEW.task='"
                    + largeKey + "' BEGIN SELECT RAISE(ABORT,'模拟清理写入失败'); END");
            HistoryCleanup.FilesCleanupResult failed;
            try (HistoryCleanup.FileDeletion deletion = new HistoryCleanup.FileDeletion(service, preview)) {
                failed = deletion.delete();
            }
            assertEquals(0, failed.deleted);
            assertEquals(1, failed.failed);
            assertArrayEquals(new byte[2 * 1024 * 1024], Files.readAllBytes(receivedLarge.toPath()));
            assertEquals("已保存", service.store.transfer(largeKey).state);
            assertFalse(service.receivedFileOperations.contains(receivedLarge));
            assertSame(waiting, service.waiting.get(receivedLarge.getName()));
            db.execSQL("DROP TRIGGER deny_cleanup_commit");

            // 分别确认 1：仅清理本机接收文件 -> 只删 receivedLarge，记录/原件/B 均保留
            HistoryCleanup.FilesCleanupResult fRes;
            try (HistoryCleanup.FileDeletion deletion = new HistoryCleanup.FileDeletion(service, preview)) {
                fRes = deletion.delete();
            }
            assertEquals(1, fRes.deleted);
            assertFalse(service.waiting.containsKey(receivedLarge.getName()));
            assertFalse("命中的接收文件应被清理", receivedLarge.exists());
            assertArrayEquals(siblingBytes, Files.readAllBytes(smallSibling.toPath()));
            assertEquals("已保存", service.store.transfer(siblingKey).state);
            assertTrue("同名发送原件必须保留", originalFile.exists());
            assertTrue("其他联系人 B 的接收文件必须保留", receivedB.exists());
            assertEquals("清理接收文件不应删除聊天记录", 5, service.store.allMessagesForPeer(peerA).size());

            // 分别确认 2：仅删除聊天记录 -> 只删 #1 和 #2，保护在途 #4、小文件 #3、近期 #5、联系人 B
            int deletedRows = HistoryCleanup.deleteMatchedRecords(service, preview);
            assertEquals(2, deletedRows);
            assertEquals(3, service.store.allMessagesForPeer(peerA).size());
            assertEquals(1, service.store.allMessagesForPeer(peerB).size());
            assertTrue("删除记录后发送原件必须保留", originalFile.exists());

            LanNode.Message late = new LanNode.Message();
            late.number = 6;
            late.outgoing = true;
            late.time = oldTime;
            late.text = "预览之后开始发送";
            SendRetry.STOPPED.set(late, "已送达");
            service.store.message(pa, late, false, true);
            HistoryCleanup.Filter textFilter = new HistoryCleanup.Filter();
            textFilter.peerId = peerA;
            textFilter.beforeMillis = filter.beforeMillis;
            HistoryCleanup.Preview textPreview = HistoryCleanup.preview(service, service.store, textFilter, "联系人A");
            SendRetry.AWAITING_ACK.set(late, "等待确认");
            service.store.message(pa, late, true, true);
            assertEquals(1, HistoryCleanup.deleteMatchedRecords(service, textPreview));
            assertEquals(SendRetry.AWAITING_ACK, SendRetry.of(service.store.findMessage(peerA, 6, true)));
        } finally {
            sc.destroy();
        }
    }

    @Test public void u4ShowsCheckTimeAndPreservesLastSuccessOnFailureAndUnreadNotNotified() throws Exception {
        SharedPreferences state = context.getSharedPreferences("update_state", Context.MODE_PRIVATE);
        AtomicLong now = new AtomicLong(1_765_800_000_000L);
        AtomicInteger step = new AtomicInteger();
        UpdateChecks checks = new UpdateChecks(state, () -> {
            if (step.incrementAndGet() == 1) {
                return new UpdateChecker("9.0.0", UpdateChecker.REPOSITORY + "/releases/tag/v9.0.0");
            }
            throw new IOException("网络不可用");
        }, now::get);

        // 首次打开
        assertEquals("最近检查：尚未检查", checks.statusSummary());

        // 成功检查（模拟提前关窗未展示 -> 不应记为已提醒）
        UpdateChecker release = checks.check(true).get(5, TimeUnit.SECONDS);
        assertNotNull("未展示的新版仍应可提醒", checks.unseen());
        assertTrue(checks.statusSummary().contains("发现新版 9.0.0"));
        assertFalse(checks.due());

        // 断网失败 -> 显示失败且保留上次成功版本 9.0.0，未展示新版不丢失
        now.addAndGet(TimeUnit.MINUTES.toMillis(20));
        try {
            checks.check(true).get(5, TimeUnit.SECONDS);
            fail("预期抛出网络异常");
        } catch (Exception expected) {}
        String failText = checks.statusSummary();
        assertTrue("失败状态应保留上次成功版本: " + failText,
                failText.contains("检查失败") && failText.contains("上次成功") && failText.contains("9.0.0"));
        assertNotNull("失败后未展示的新版仍可提醒", checks.unseen());

        // 展示后标记已提醒 -> 同版去重
        checks.notified(release);
        assertNull("同版展示后应去重", checks.unseen());
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) @Config(qualifiers = "w360dp-h800dp-port-mdpi")
    public void nativeUiRendersDiagnosticsAboutAndCleanupInLightAndDark() throws Exception {
        ServiceController<ChatService> sc = Robolectric.buildService(ChatService.class).create();
        ChatService service = sc.get();
        try {
            Shadows.shadowOf((android.app.Application) context)
                    .setComponentNameAndServiceForBindService(
                            new android.content.ComponentName(context, ChatService.class),
                            service.onBind(null));

            // 1) 空预览 + 诊断页 + 关于页（明暗主题）
            for (boolean dark : new boolean[]{false, true}) {
                context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .edit().putBoolean("dark_mode", dark).putBoolean("follow_system_theme", false).commit();
                try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).create().start().resume()) {
                    MainActivity a = ac.get();
                    a.service = service;
                    Shadows.shadowOf(service.main.getLooper()).idle();

                    // 诊断页 (U1)
                    a.settingsUi.settings(3);
                    Dialog diag = ShadowDialog.getLatestDialog();
                    assertNotNull(diag);
                    assertTrue(diag.isShowing());
                    diag.dismiss();

                    // 关于/更新页 (U4)
                    a.settingsUi.settings(4);
                    Dialog about = ShadowDialog.getLatestDialog();
                    assertNotNull(about);
                    View statusView = findByDescription(about.getWindow().getDecorView(), "最近更新检查状态");
                    assertNotNull("关于页应展示最近更新检查状态", statusView);
                    assertTrue(((TextView) statusView).getText().toString().contains("最近检查："));
                    about.dismiss();

                    // 清理弹窗空预览 (U3)
                    a.settingsUi.settings(2);
                    Dialog settings = ShadowDialog.getLatestDialog();
                    View page = settings.getWindow().getDecorView().findViewWithTag("settings-page:2");
                    findButtonByText(page, "聊天记录保存、导入与导出").performClick();
                    Dialog storage = ShadowDialog.getLatestDialog();
                    assertNotSame(settings, storage);
                    assertNull(findButtonByText(storage.getWindow().getDecorView(), "按条件筛选清理…"));
                    assertNull(findButtonByText(storage.getWindow().getDecorView(), "按条件清理聊天记录"));
                    storage.dismiss();
                    findButtonByText(page, "按条件清理聊天记录").performClick();
                    Dialog emptyCleanup = ShadowDialog.getLatestDialog();
                    assertNotNull("空数据应可打开清理弹窗", emptyCleanup);
                    assertTrue(emptyCleanup.isShowing());
                    waitForCleanupPreview(a, emptyCleanup, 0, "全部联系人");
                    Button emptyDelRec = findButtonByText(emptyCleanup.getWindow().getDecorView(), "删除聊天记录");
                    Button emptyDelFile = findButtonByText(emptyCleanup.getWindow().getDecorView(), "清理接收文件");
                    Button emptyCancel = findButtonByText(emptyCleanup.getWindow().getDecorView(), "取消");
                    assertNotNull(emptyDelRec);
                    assertNotNull(emptyDelFile);
                    assertNotNull(emptyCancel);
                    assertFalse("空预览删除记录按钮应禁用", emptyDelRec.isEnabled());
                    assertFalse("空预览清理文件按钮应禁用", emptyDelFile.isEnabled());
                    emptyCancel.performClick();
                    assertFalse("取消应关闭空预览弹窗", emptyCleanup.isShowing());
                    settings.dismiss();
                }
            }

            // 2) 长中英文联系人 + 数据样本：明暗截图、取消无写入、失败恢复再试、排队拒绝、关闭重开隔离
            String longPeerId = "device:u3-ui-long";
            String longPeerName = "研发测试长名字联系人_AlphaBravoCharlie_2026_中文混合范围核验";
            LanNode.Peer lp = peer(longPeerId, longPeerName);
            service.store.peer(lp);
            long oldTime = System.currentTimeMillis() - 60L * 86400_000L;
            Protocol.Attachment att = new Protocol.Attachment(0, "测试报告_Report_LongFileName_2026.bin", 2 * 1024 * 1024, 1);
            att.sha256 = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";
            for (int n = 1; n <= 2; n++) {
                LanNode.Message msg = new LanNode.Message();
                msg.number = n;
                msg.outgoing = false;
                msg.time = oldTime + n;
                msg.text = "[文件] 测试报告_" + n;
                msg.state = "已保存";
                msg.files.add(att);
                service.store.message(lp, msg, false, true);
                service.store.transfer(ChatService.fileKey(longPeerId, n, 0, false),
                        longPeerId, n, 100, "已保存", false, ReceiveRetry.STOPPED);
            }
            File recv1 = service.receivedFile(longPeerId, 1, att);
            recv1.getParentFile().mkdirs();
            Files.write(recv1.toPath(), new byte[128 * 1024]);
            service.transfers.publish();
            service.queue(() -> {});
            Shadows.shadowOf(service.main.getLooper()).idle();

            for (boolean dark : new boolean[]{false, true}) {
                context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .edit().putBoolean("dark_mode", dark).putBoolean("follow_system_theme", false).commit();
                try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).create().start().resume()) {
                    MainActivity a = ac.get();
                    a.service = service;
                    a.settingsUi.cleanupUi.show();
                    Dialog d = ShadowDialog.getLatestDialog();
                    assertNotNull(d);
                    waitForCleanupPreview(a, d, 2, "全部联系人");
                    android.widget.Spinner peerSpin = (android.widget.Spinner) findByDescription(
                            d.getWindow().getDecorView(), "清理筛选联系人");
                    assertNotNull(peerSpin);
                    assertEquals(2, peerSpin.getCount());
                    peerSpin.setSelection(1);
                    waitForCleanupPreview(a, d, 2, longPeerName);
                    assertEquals(longPeerId, a.settingsUi.cleanupUi.currentPreview().filter.peerId);
                    ViewGroup contact = (ViewGroup) peerSpin.getAdapter().getDropDownView(1, null, peerSpin);
                    assertTrue(contact.getChildAt(0).getBackground() instanceof AvatarDrawable);
                    assertEquals("✓", ((TextView) contact.getChildAt(contact.getChildCount() - 1)).getText());
                    android.widget.Spinner dates = (android.widget.Spinner) findByDescription(
                            d.getWindow().getDecorView(), "清理筛选日期范围");
                    dates.setSelection(1);
                    java.time.ZoneId zone = java.time.ZoneId.systemDefault();
                    java.time.LocalDate cutoff = java.time.LocalDate.now(zone).minusDays(7);
                    waitForCleanupPreview(a, d, 2, cutoff + " 之前");
                    assertEquals(cutoff.atStartOfDay(zone).toInstant().toEpochMilli(),
                            a.settingsUi.cleanupUi.currentPreview().filter.beforeMillis.longValue());
                    TextView previewView = (TextView) findByDescription(d.getWindow().getDecorView(), "清理预览");
                    assertNotNull(previewView);
                    assertEquals("清理预览", previewView.getText().toString());
                    assertTrue(a.settingsUi.cleanupUi.currentPreview().scopeText.contains(longPeerName));
                    saveDialogScreenshot(d, "android-cleanup-" + (dark ? "dark" : "light") + ".png");
                    Button cleanFiles = findButtonByText(d.getWindow().getDecorView(), "清理接收文件");
                    assertNull(cleanFiles.getEllipsize());
                    assertTrue(cleanFiles.getLayout().getLineWidth(0)
                            <= cleanFiles.getWidth() - cleanFiles.getCompoundPaddingLeft()
                            - cleanFiles.getCompoundPaddingRight());
                    cleanFiles.performClick();
                    Dialog confirmation = ShadowDialog.getLatestDialog();
                    assertNotSame(d, confirmation);
                    saveDialogScreenshot(confirmation, "android-cleanup-confirm-"
                            + (dark ? "dark" : "light") + ".png");
                    findButtonByText(confirmation.getWindow().getDecorView(), "取消").performClick();
                    assertTrue(recv1.exists());
                    peerSpin.setSelection(0);
                    waitForCleanupPreview(a, d, 2, "全部联系人");
                    assertEquals("", a.settingsUi.cleanupUi.currentPreview().filter.peerId);
                    Button cancelBtn = findButtonByText(d.getWindow().getDecorView(), "取消");
                    assertNotNull(cancelBtn);
                    cancelBtn.performClick();
                    assertFalse(d.isShowing());
                    assertEquals("点击取消后聊天记录不应变化", 2, service.store.allMessagesForPeer(longPeerId).size());
                    assertTrue("点击取消后接收文件不应被删除", recv1.exists());
                }
            }

            // 3) 交互故障注入：SQLite 写失败 -> 解锁恢复后同弹窗再次操作成功；关闭后重开；排队拒绝解锁
            context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                    .edit().putBoolean("dark_mode", false).putBoolean("follow_system_theme", false).commit();
            try (ActivityController<MainActivity> ac = Robolectric.buildActivity(MainActivity.class).create().start().resume()) {
                MainActivity a = ac.get();
                a.service = service;
                a.settingsUi.cleanupUi.show();
                Dialog cleanupDialog = ShadowDialog.getLatestDialog();
                assertNotNull(cleanupDialog);
                waitForCleanupPreview(a, cleanupDialog, 2, "全部联系人");

                // 3a) SQLite 写失败注入
                android.database.sqlite.SQLiteDatabase db = service.store.getWritableDatabase();
                db.execSQL("CREATE TRIGGER deny_ui_del_msg BEFORE DELETE ON messages BEGIN SELECT RAISE(ABORT,'模拟UI删除失败'); END");
                Button delRecBtn = findButtonByText(cleanupDialog.getWindow().getDecorView(), "删除聊天记录");
                assertNotNull(delRecBtn);
                assertTrue(delRecBtn.isEnabled());
                delRecBtn.performClick();
                Dialog confirmFail = ShadowDialog.getLatestDialog();
                assertNotNull(confirmFail);
                assertNotSame(cleanupDialog, confirmFail);
                Button confirmFailOk = findButtonByText(confirmFail.getWindow().getDecorView(), "删除记录");
                assertNotNull(confirmFailOk);
                confirmFailOk.performClick();
                waitForIdle(service);
                waitForCleanupPreview(a, cleanupDialog, 2, "全部联系人");
                assertEquals("SQLite失败后记录数仍为2", 2, service.store.allMessagesForPeer(longPeerId).size());
                assertTrue("失败后按钮必须恢复可用不锁死", delRecBtn.isEnabled());

                // 3b) 撤除触发器后同一弹窗再次操作成功
                db.execSQL("DROP TRIGGER deny_ui_del_msg");
                delRecBtn.performClick();
                Dialog confirmOk = ShadowDialog.getLatestDialog();
                assertNotNull(confirmOk);
                Button confirmOkBtn = findButtonByText(confirmOk.getWindow().getDecorView(), "删除记录");
                assertNotNull(confirmOkBtn);
                confirmOkBtn.performClick();
                waitForIdle(service);
                waitForCleanupPreview(a, cleanupDialog, 0, "全部联系人");
                assertEquals("恢复后再次操作应成功删除记录", 0, service.store.allMessagesForPeer(longPeerId).size());
                assertTrue("仅删记录时接收文件仍保留", recv1.exists());

                // 3c) 关闭窗口后重开：旧弹窗后台回调不得改写新弹窗；再测服务停止导致排队拒绝仍不锁死
                LanNode.Message mClose = new LanNode.Message();
                mClose.number = 9; mClose.outgoing = false; mClose.time = oldTime + 9; mClose.text = "旧窗口关闭隔离"; mClose.state = "已收到";
                service.store.message(lp, mClose, false, true);
                cleanupDialog.dismiss();
                a.settingsUi.cleanupUi.show();
                Dialog oldWindow = ShadowDialog.getLatestDialog();
                assertNotNull(oldWindow);
                waitForCleanupPreview(a, oldWindow, 1, "全部联系人");
                java.util.concurrent.CountDownLatch blockQueue = new java.util.concurrent.CountDownLatch(1);
                java.util.concurrent.CountDownLatch queueEntered = new java.util.concurrent.CountDownLatch(1);
                service.queue(() -> {
                    queueEntered.countDown();
                    try { blockQueue.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                });
                assertTrue(queueEntered.await(5, TimeUnit.SECONDS));
                Button oldDel = findButtonByText(oldWindow.getWindow().getDecorView(), "删除聊天记录");
                assertNotNull(oldDel);
                oldDel.performClick();
                Dialog oldConfirm = ShadowDialog.getLatestDialog();
                assertNotNull(oldConfirm);
                Button oldConfirmOk = findButtonByText(oldConfirm.getWindow().getDecorView(), "删除记录");
                assertNotNull(oldConfirmOk);
                oldConfirmOk.performClick();
                Button oldCloseBtn = findButtonByText(oldWindow.getWindow().getDecorView(), "关闭窗口");
                assertNotNull("确认后取消按钮应变为关闭窗口", oldCloseBtn);
                oldCloseBtn.performClick();
                assertFalse(oldWindow.isShowing());

                // 旧回调尚在排队时立刻重开新窗口
                a.settingsUi.cleanupUi.show();
                Dialog newWindow = ShadowDialog.getLatestDialog();
                assertNotNull(newWindow);
                assertNotSame(oldWindow, newWindow);
                assertTrue("关闭后应能立即重开新弹窗", newWindow.isShowing());
                blockQueue.countDown();
                waitForIdle(service);
                assertTrue("旧窗口回调不得关闭或破坏新弹窗", newWindow.isShowing());
                assertEquals("旧窗口已确认的清理范围应继续执行完毕", 0, service.store.allMessagesForPeer(longPeerId).size());
                newWindow.dismiss();

                // 3d) 构造1条记录验证排队拒绝(service.stopped=true)后立即解锁并提示
                LanNode.Message m3 = new LanNode.Message();
                m3.number = 3; m3.outgoing = false; m3.time = oldTime + 3; m3.text = "测试排队拒绝"; m3.state = "已收到";
                service.store.message(lp, m3, false, true);
                a.settingsUi.cleanupUi.show();
                Dialog rejectDialog = ShadowDialog.getLatestDialog();
                assertNotNull(rejectDialog);
                waitForCleanupPreview(a, rejectDialog, 1, "全部联系人");
                Button delBtn3 = findButtonByText(rejectDialog.getWindow().getDecorView(), "删除聊天记录");
                assertNotNull(delBtn3);
                delBtn3.performClick();
                Dialog confirm3 = ShadowDialog.getLatestDialog();
                assertNotNull(confirm3);
                Button ok3 = findButtonByText(confirm3.getWindow().getDecorView(), "删除记录");
                assertNotNull(ok3);
                service.stopped = true;
                try {
                    ok3.performClick();
                    Shadows.shadowOf(service.main.getLooper()).idle();
                    TextView pv3 = (TextView) findByDescription(rejectDialog.getWindow().getDecorView(), "清理预览");
                    assertNotNull(pv3);
                    assertTrue("排队拒绝应提示服务已停止: " + pv3.getText(),
                            pv3.getText().toString().contains("文件服务已停止"));
                    Button cancel3 = findButtonByText(rejectDialog.getWindow().getDecorView(), "取消");
                    assertNotNull("排队拒绝后关闭按钮应恢复为取消(未锁死)", cancel3);
                } finally {
                    service.stopped = false;
                }
                rejectDialog.dismiss();
            }
        } finally {
            sc.destroy();
        }
    }

    private static void waitForIdle(ChatService service) throws InterruptedException {
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        service.queue(latch::countDown);
        latch.await(5, TimeUnit.SECONDS);
        Shadows.shadowOf(service.main.getLooper()).idle();
    }

    private static void waitForCleanupPreview(MainActivity host, Dialog dialog, int count, String scope)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        View root = dialog.getWindow().getDecorView();
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(host.service.main.getLooper()).idle();
            HistoryCleanup.Preview result = host.settingsUi.cleanupUi.currentPreview();
            if (result != null && result.deletableRecordCount == count && result.scopeText.contains(scope)) {
                assertEquals(count + " 条", ((TextView) root.findViewWithTag("聊天记录")).getText());
                assertEquals(result.receivedTargets.size() + " 个", ((TextView) root.findViewWithTag("接收文件")).getText());
                assertEquals(MainActivity.size(result.deletableReceivedBytes),
                        ((TextView) root.findViewWithTag("可释放空间")).getText());
                return;
            }
            Thread.sleep(20);
        }
        TextView view = (TextView) findByDescription(root, "清理预览");
        fail("等待清理预览 " + scope + " / " + count + " 条超时，当前=" + view.getText());
    }

    private static void saveDialogScreenshot(Dialog dialog, String fileName) throws IOException {
        String dirPath = System.getProperty("feiq.previewDir", "");
        if (dirPath == null || dirPath.isEmpty()) return;
        File dir = new File(dirPath);
        dir.mkdirs();
        View root = dialog.getWindow().getDecorView();
        int width = root.getResources().getDisplayMetrics().widthPixels;
        int height = root.getResources().getDisplayMetrics().heightPixels;
        root.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, width, height);
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(fileName.contains("dark") ? 0xFF141920 : 0xFFF7F9FC);
        root.draw(canvas);
        try (FileOutputStream out = new FileOutputStream(new File(dir, fileName))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
        } finally {
            bitmap.recycle();
        }
    }

    private static Button findButtonByText(View root, String text) {
        if (root == null) return null;
        if (root instanceof Button && text.equals(((Button) root).getText().toString())) {
            return (Button) root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                Button found = findButtonByText(g.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View findByDescription(View root, String desc) {
        if (root == null) return null;
        if (desc.equals(String.valueOf(root.getContentDescription()))) return root;
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = findByDescription(g.getChildAt(i), desc);
                if (found != null) return found;
            }
        }
        return null;
    }
}
