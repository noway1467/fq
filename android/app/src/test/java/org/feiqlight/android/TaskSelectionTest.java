package org.feiqlight.android;

import android.app.Dialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.feiqlight.android.TaskSourceTest.Fixture;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowToast;
import static org.feiqlight.android.TaskSourceTest.file;
import static org.feiqlight.android.TaskSourceTest.peer;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w393dp-h750dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class TaskSelectionTest extends UiTestSupport {
    private static View decor(Dialog dialog) { return dialog.getWindow().getDecorView(); }

    private static TextView text(Dialog dialog, String label) {
        return (TextView) descendants(decor(dialog)).stream().filter(v -> v instanceof TextView
                && label.contentEquals(((TextView) v).getText()) && v.getVisibility() == View.VISIBLE)
                .findFirst().orElseThrow(() -> new AssertionError("未找到 " + label));
    }

    private static void select(TaskAdapter tasks, int index) {
        View row = tasks.getView(index, null, tasks.rows);
        if (tasks.selected.active()) assertTrue(tasks.rows.performItemClick(row, index, index));
        else assertTrue(tasks.rows.getOnItemLongClickListener().onItemLongClick(tasks.rows, row, index, index));
    }

    private static View actionState(TaskAdapter tasks, String name, boolean enabled) {
        View action = descendants(decor(tasks.dialog)).stream().filter(v -> v instanceof IconButton
                && name.equals(v.getContentDescription()) && v.getVisibility() == View.VISIBLE)
                .findFirst().orElseThrow(() -> new AssertionError("未找到多选图标 " + name));
        assertEquals(name, action.getTooltipText());
        assertEquals(name, enabled, action.isEnabled());
        assertEquals(name, enabled, action.getAlpha() == 1f);
        return action;
    }

    private static void action(TaskAdapter tasks, String name) {
        assertTrue(actionState(tasks, name, true).performClick());
    }

    @Test public void selectedReceivesSpanPagesAndRespectSelectionChanges() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer sender = peer("picked", "选择设备");
            f.contacts(sender);
            LanNode.Message batch = file(sender.id(), 32, "first.txt", 200).message;
            for (int i = 1; i <= 52; i++) batch.files.add(new Protocol.Attachment(i, "文件" + i, 1, 1));
            f.io.submit(() -> f.store.message(sender, batch, false, false)).get(5, TimeUnit.SECONDS);
            for (int id : new int[]{0, 1, 52}) {
                Protocol.Attachment file = batch.files.get(id);
                String name = f.service.receivedFile(sender, batch.number, file).getName();
                f.service.waiting.put(name, new ChatService.ReceiveRequest(sender, batch.number, file));
                f.state(new ChatStore.FileTask(sender.id(), batch, file), 1, "排队中", null);
            }
            f.show();
            TaskAdapter tasks = f.activity.taskAdapter;
            CountDownLatch release = new CountDownLatch(1);
            var pending = f.service.archive.submit(() -> release.await(5, TimeUnit.SECONDS));
            try {
                f.menu();
                clickDialogButton("暂停全部接收");
                select(tasks, 0);
                assertTrue(tasks.selected.exit());
                select(tasks, 0);
            } finally {
                release.countDown();
            }
            assertTrue(pending.get(5, TimeUnit.SECONDS));
            settle(f.service);
            assertFalse(f.activity.transferTasksUi.batchActions.isBusy());
            assertEquals("多选后仍执行了旧的全列表暂停", "排队中", f.service.progress(sender.id(), 32, 1, false).state);
            ChatStore.FileTask first = tasks.items.get(0);
            assertTrue(tasks.next.performClick());
            f.awaitPages();
            actionState(tasks, "暂停接收", true);
            f.state(first, 1, "已暂停", null);
            tasks.refresh();
            actionState(tasks, "暂停接收", false);
            actionState(tasks, "继续接收", true);
            f.state(first, 1, "排队中", null);
            tasks.refresh();
            actionState(tasks, "暂停接收", true);
            select(tasks, 2);
            assertNotNull(text(tasks.dialog, "已选 2 项"));
            assertTrue(tasks.previous.performClick());
            f.awaitPages();
            assertTrue(((CheckBox) f.taskRow(0).findViewWithTag("task-check")).isChecked());
            assertFalse(((CheckBox) f.taskRow(1).findViewWithTag("task-check")).isChecked());
            assertEquals(View.GONE, f.taskRow(0).findViewWithTag("task-actions").getVisibility());
            actionState(tasks, "继续接收", false);
            actionState(tasks, "删除文件", false);
            action(tasks, "暂停接收");
            settle(f.service);
            for (int id : new int[]{0, 52}) assertEquals("已暂停", f.service.progress(sender.id(), 32, id, false).state);
            assertEquals("排队中", f.service.progress(sender.id(), 32, 1, false).state);
            assertFalse(tasks.selected.active());
            // 占满接收并发，继续后核对手动队列，避免触发真实网络。
            f.service.activeReceives.put("other", new ChatService.ReceiveRequest(sender, 77, batch.files.get(1)));
            select(tasks, 0);
            actionState(tasks, "暂停接收", false);
            action(tasks, "继续接收");
            settle(f.service);
            assertEquals("排队中", f.service.progress(sender.id(), 32, 0, false).state);
            assertEquals("已暂停", f.service.progress(sender.id(), 32, 52, false).state);
            select(tasks, 0);
            f.input().setText("first");
            assertFalse(tasks.selected.active());
            settle(f.service);
            select(tasks, 0);
            f.activity.onBackPressed();
            assertTrue(tasks.dialog.isShowing());
            assertFalse(tasks.selected.active());
            select(tasks, 0);
            f.pick("peer:" + sender.id());
            assertFalse(tasks.selected.active());
            f.awaitPages();
            select(tasks, 0);
            text(tasks.dialog, "已完成").performClick();
            assertFalse(tasks.selected.active());
            f.awaitPages();
            assertEquals(0, tasks.getCount());
        }
    }

    @Test public void ineligibleSelectionKeepsRunningResumeSummary() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer sender = peer("summary", "接收汇总");
            f.contacts(sender);
            f.show();
            ChatStore.FileTask sent = file(sender.id(), 20, "原件.txt", 200);
            sent.message.outgoing = true;
            ChatStore.FileTask saved = file(sender.id(), 21, "已保存.txt", 100);
            Files.write(f.service.receivedFile(sender, 21, saved.file).toPath(), new byte[]{1});
            ResumeProgress batch = f.service.transfers.resumed;
            batch.add("first", true);
            batch.add("second", true);
            f.rows(sent, saved);
            TaskAdapter tasks = f.activity.taskAdapter;
            select(tasks, 0);
            actionState(tasks, "暂停接收", false);
            actionState(tasks, "继续接收", false);
            actionState(tasks, "删除记录", true);
            select(tasks, 1);
            actionState(tasks, "暂停接收", false);
            actionState(tasks, "继续接收", false).performClick();
            actionState(tasks, "选择删除方式", true);
            select(tasks, 0);
            actionState(tasks, "暂停接收", false);
            actionState(tasks, "继续接收", false);
            actionState(tasks, "删除文件", true);
            f.activity.service = null;
            try {
                tasks.selected.reconcile();
                actionState(tasks, "删除文件", false);
                actionState(tasks, "退出多选", true);
            } finally {
                f.activity.service = f.service;
            }
            tasks.selected.reconcile();
            actionState(tasks, "删除文件", true);
            assertTrue(tasks.selected.active());
            assertEquals("本次接收 0 / 2", batch.summary());
        }
    }

    @Test public void connectionChangeKeepsCommittedDeletesAndNewReceive() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer sender = peer("switched", "切换连接");
            f.contacts(sender);
            LanNode.Message batch = file(sender.id(), 90, "first.txt", 200).message;
            batch.state = "已保存";
            for (int id = 1; id < 4; id++) batch.files.add(new Protocol.Attachment(id, "同批" + id, 1, 1));
            f.io.submit(() -> f.store.message(sender, batch, false, false)).get(5, TimeUnit.SECONDS);
            List<File> files = new ArrayList<>();
            for (Protocol.Attachment item : batch.files) {
                File target = f.service.receivedFile(sender, batch.number, item);
                Files.write(target.toPath(), new byte[]{(byte) item.id});
                files.add(target);
            }
            FileFeaturesTest.Docs docs = FileFeaturesTest.provider(f.service);
            f.service.storage.choose(DocumentsContract.buildTreeDocumentUri("feiq.documents", "root"),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            f.service.storage.save(files.get(2), "文档.txt", new LanNode.Transfer());
            f.show();
            TaskAdapter tasks = f.activity.taskAdapter;
            for (int i = 0; i < files.size(); i++) select(tasks, i);
            action(tasks, "删除文件");
            settle(f.service);
            // 第三项写入 SQLite 后，停在 SAF 摘要核验，第四项还没有开始。
            docs.openedGate = new CountDownLatch(1);
            docs.releaseGate = new CountDownLatch(1);
            ChatService.ReceiveRequest replacement = new ChatService.ReceiveRequest(sender, 90, batch.files.get(1));
            String replaced = files.get(1).getName();
            try {
                clickDialogButton("删除文件");
                assertTrue(docs.openedGate.await(5, TimeUnit.SECONDS));
                f.service.connectionEpoch++;
                f.service.waiting.put(replaced, replacement);
                f.state(tasks.items.get(1), 1, "排队中", null);
                shadowOf(Looper.getMainLooper()).idle();
                assertEquals("本机文件已删除", f.activity.taskState(tasks.items.get(0)));
            } finally {
                docs.releaseGate.countDown();
            }
            settle(f.service);
            assertFalse(files.get(0).exists());
            assertFalse(files.get(1).exists());
            assertTrue(docs.files.isEmpty());
            assertArrayEquals(new byte[]{3}, Files.readAllBytes(files.get(3).toPath()));
            assertEquals("本机文件已删除", f.store.incomingFile(sender.id(), 90, 2).state);
            assertEquals("本机文件已删除", f.service.progress(sender.id(), 90, 2, false).state);
            assertEquals("已保存", f.activity.taskState(tasks.items.get(3)));
            assertSame(replacement, f.service.waiting.get(replaced));
            assertEquals("排队中", f.service.progress(sender.id(), 90, 1, false).state);
            String feedback = ShadowToast.getTextOfLatestToast();
            assertTrue(feedback, feedback.contains("已删除 3 个") && feedback.contains("跳过 1 个")
                    && feedback.contains("连接状态已变更"));
            assertTrue(f.service.receivedFileOperations.isEmpty());
        }
    }

    @Test public void confirmationProtectsUnselectedSiblingOriginalBusyAndChangedFiles() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer sender = peer("deletion", "任务删除");
            f.contacts(sender);
            LanNode.Message batch = file(sender.id(), 15, "已选.txt", 200).message;
            batch.state = "已保存";
            for (int id = 1; id < 4; id++) batch.files.add(new Protocol.Attachment(id, "同批" + id, 1, 1));
            LanNode.Message sent = file(sender.id(), 15, "原件.txt", 100).message;
            sent.outgoing = true;
            File original = new File(f.service.getCacheDir(), "原件.txt");
            Files.write(original.toPath(), new byte[]{55});
            sent.localPaths.add(original.getAbsolutePath());
            f.io.submit(() -> {
                f.store.message(sender, batch, false, false);
                f.store.message(sender, sent, false, false);
            }).get(5, TimeUnit.SECONDS);
            List<File> received = new ArrayList<>();
            for (Protocol.Attachment item : batch.files) {
                File local = f.service.receivedFile(sender, batch.number, item);
                Files.write(local.toPath(), new byte[]{(byte) item.id});
                received.add(local);
            }
            File guest = new File(received.get(0).getParentFile(), "a".repeat(64));
            Files.write(guest.toPath(), new byte[]{44});
            f.service.getSharedPreferences("guest_received", 0).edit().putString(guest.getName(), "访客.txt").commit();
            f.show();
            TaskAdapter tasks = f.activity.taskAdapter;
            assertEquals(6, tasks.getCount());
            for (int i = 0; i < tasks.getCount(); i++) if (tasks.items.get(i).file.id != 1) select(tasks, i);
            action(tasks, "选择删除方式");
            clickDialogButton("删除所选文件 (4)");
            settle(f.service);
            clickDialogButton("取消");
            assertTrue(tasks.selected.active());
            assertTrue(received.get(0).exists());
            action(tasks, "选择删除方式");
            clickDialogButton("删除所选文件 (4)");
            settle(f.service);
            Dialog confirmation = ShadowDialog.getLatestDialog();
            Button confirm = (Button) text(confirmation, "删除文件");
            Files.write(received.get(2).toPath(), new byte[]{23, 24});
            f.service.receivedFileOperations.add(received.get(3));
            try {
                assertTrue(confirm.performClick());
                confirm.performClick();
                settle(f.service);
                assertFalse(received.get(0).exists());
                assertFalse(guest.exists());
                assertTrue(f.service.getSharedPreferences("guest_received", 0).contains(guest.getName()));
                assertArrayEquals(new byte[]{1}, Files.readAllBytes(received.get(1).toPath()));
                assertArrayEquals(new byte[]{23, 24}, Files.readAllBytes(received.get(2).toPath()));
                assertArrayEquals(new byte[]{3}, Files.readAllBytes(received.get(3).toPath()));
                assertArrayEquals(new byte[]{55}, Files.readAllBytes(original.toPath()));
                assertEquals(4, f.store.findMessage(sender.id(), 15, false).files.size());
                assertEquals("本机文件已删除", f.service.progress(sender.id(), 15, 0, false).state);
                assertEquals(1, f.service.receivedFileOperations.size());
                assertTrue(f.service.receivedFileOperations.contains(received.get(3)));
                assertFalse(tasks.selected.active());
            } finally {
                f.service.receivedFileOperations.remove(received.get(3));
            }
        }
    }

    @Test public void partialDeletePublishesSuccessAndReleasesFailedTaskForRetry() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer sender = peer("retry-files", "文件设备");
            f.contacts(sender);
            LanNode.Message batch = file(sender.id(), 89, "first.txt", 200).message;
            batch.state = "已保存";
            batch.files.add(new Protocol.Attachment(1, "第二项.txt", 1, 1));
            batch.files.add(new Protocol.Attachment(2, "预检时失效.txt", 1, 1));
            f.io.submit(() -> f.store.message(sender, batch, false, false)).get(5, TimeUnit.SECONDS);
            File first = f.service.receivedFile(sender, batch.number, batch.files.get(0));
            File second = f.service.receivedFile(sender, batch.number, batch.files.get(1));
            File unavailable = f.service.receivedFile(sender, batch.number, batch.files.get(2));
            Files.write(first.toPath(), new byte[]{1});
            Files.write(second.toPath(), new byte[]{2});
            Files.write(unavailable.toPath(), new byte[]{3});
            f.show();
            TaskAdapter tasks = f.activity.taskAdapter;
            Files.delete(unavailable.toPath());
            Files.createDirectory(unavailable.toPath());
            var db = f.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_task BEFORE INSERT ON transfer_states WHEN NEW.task LIKE '%/1/false' "
                    + "AND NEW.state='本机文件已删除' BEGIN SELECT RAISE(ABORT,'任务删除写入失败'); END");
            select(tasks, 0);
            select(tasks, 1);
            select(tasks, 2);
            action(tasks, "删除文件");
            settle(f.service);
            clickDialogButton("删除文件");
            settle(f.service);
            assertFalse(first.exists());
            assertArrayEquals(new byte[]{2}, Files.readAllBytes(second.toPath()));
            assertEquals("本机文件已删除", f.store.incomingFile(sender.id(), 89, 0).state);
            assertEquals("已保存", f.store.incomingFile(sender.id(), 89, 1).state);
            assertTrue(ShadowToast.getTextOfLatestToast().contains("失败 1 个"));
            assertTrue(ShadowToast.getTextOfLatestToast().contains("聊天记录写入失败"));
            assertTrue(f.service.receivedFileOperations.isEmpty());
            db.execSQL("DROP TRIGGER deny_task");
            select(tasks, 0);
            select(tasks, 1);
            action(tasks, "选择删除方式");
            clickDialogButton("删除所选文件 (1)");
            settle(f.service);
            clickDialogButton("删除文件");
            settle(f.service);
            assertFalse(second.exists());
            assertTrue(f.service.receivedFileOperations.isEmpty());
            assertEquals(3, f.store.findMessage(sender.id(), 89, false).files.size());
        }
    }

    @Test public void savedProgressSupersedesOldRowUntilNextStorageCheck() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer sender = peer("fresh-save", "接收设备");
            f.contacts(sender);
            ChatStore.FileTask item = file(sender.id(), 62, "新文件.txt", 200);
            f.io.submit(() -> f.store.message(sender, item.message, false, false)).get(5, TimeUnit.SECONDS);
            f.show();
            TaskAdapter tasks = f.activity.taskAdapter;
            ChatStore.FileTask before = tasks.items.get(0);
            assertFalse(before.stored);
            File local = f.service.receivedFile(sender, item.message.number, item.file);
            Files.write(local.toPath(), new byte[]{42});
            ChatService.FileProgress saved = f.service.transfers.receiveProgress(sender.id(), item.message.number,
                    item.file.id, 100, "已保存", 0, null, org.feiqlight.android.core.ReceiveRetry.STOPPED);
            saved.openUri = ReceivedFileProvider.uri(f.service, local, item.file.name);
            settle(f.service);
            assertEquals("已保存", f.activity.taskState(before));
            assertEquals(saved.openUri, f.activity.taskUri(before));
            assertTrue(descendants(f.taskRow(0)).stream().anyMatch(view -> view instanceof IconButton
                    && "打开".contentEquals(view.getContentDescription()) && view.getVisibility() == View.VISIBLE));
            Files.delete(local.toPath());
            f.activity.transferTasksUi.taskActions(before);
            UiTest.awaitFileQuery(f.activity);
            assertEquals("本机文件已删除", f.activity.taskState(before));
            assertNull(f.activity.taskUri(before));
            assertNotNull(text(ShadowDialog.getLatestDialog(), "重新接收"));
        }
    }

    @Test public void mixedDeletionKeepsOriginalAndReceivedCopyAndChatDeletesOneFile() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer contact = peer("mix", "手机");
            f.contacts(contact);
            LanNode.Message sent = file(contact.id(), 88, "原件.txt", 200).message;
            sent.outgoing = true;
            sent.state = "已送达";
            sent.files.add(new Protocol.Attachment(1, "同批.txt", 3, 1));
            File original = new File(f.service.getFilesDir(), "原件.txt");
            Files.write(original.toPath(), new byte[]{3, 2, 1});
            sent.localPaths.add(original.getAbsolutePath());
            sent.localPaths.add(original.getAbsolutePath());
            LanNode.Message saved = file(contact.id(), 89, "已保存.txt", 100).message;
            saved.state = "已保存";
            File local = f.service.receivedFile(contact, saved.number, saved.files.get(0));
            Files.write(local.toPath(), new byte[]{5});
            f.io.submit(() -> {
                f.store.message(contact, sent, false, false);
                f.store.message(contact, saved, false, false);
                f.store.transfer(ChatService.fileKey(contact.id(), 89, 0, false), contact.id(), 89, 100, "已保存");
            }).get(5, TimeUnit.SECONDS);
            f.show();
            TaskAdapter tasks = f.activity.taskAdapter;
            select(tasks, 0);
            select(tasks, 2);
            action(tasks, "选择删除方式");
            assertNotNull(text(ShadowDialog.getLatestDialog(), "删除所选文件 (1)"));
            clickDialogButton("删除所选记录 (2)");
            assertTrue(descendants(decor(ShadowDialog.getLatestDialog())).stream().anyMatch(v -> v instanceof TextView
                    && ((TextView) v).getText().toString().contains("将同时停止未完成的发送邀请")));
            clickDialogButton("删除记录");
            settle(f.service);
            f.awaitPages();
            assertArrayEquals(new byte[]{5}, Files.readAllBytes(local.toPath()));
            assertTrue(f.store.findMessage(contact.id(), 89, false).files.isEmpty());
            LanNode.Message remaining = f.store.findMessage(contact.id(), 88, true);
            assertEquals(1, remaining.files.size());
            assertEquals(1, remaining.files.get(0).id);
            tasks.dialog.dismiss();
            f.activity.open(contact.id());
            settle(f.service);
            f.activity.fileActionsUi.sentFileActions(null, "同批.txt", remaining, contact, 1);
            assertNotNull(text(ShadowDialog.getLatestDialog(), "原文件已删除或读取授权已失效"));
            clickDialogButton("删除记录");
            assertNotNull(text(ShadowDialog.getLatestDialog(), "删除此附件记录？"));
            clickDialogButton("删除记录");
            settle(f.service);
            assertTrue(f.store.findMessage(contact.id(), 88, true).files.isEmpty());
            assertArrayEquals(new byte[]{3, 2, 1}, Files.readAllBytes(original.toPath()));
        }
    }

    @Test public void recordMenuKeepsRedownloadAndProtectsRestoredFile() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer sender = peer("missing", "接收设备");
            f.contacts(sender);
            LanNode.Message message = file(sender.id(), 63, "报告 English.txt", 200).message;
            message.state = "已保存";
            message.text = "";
            String key = ChatService.fileKey(sender.id(), message.number, 0, false);
            f.io.submit(() -> {
                f.store.message(sender, message, false, false);
                f.store.transfer(key, sender.id(), message.number, 100, "已保存");
            }).get(5, TimeUnit.SECONDS);
            File local = f.service.receivedFile(sender, message.number, message.files.get(0));
            DownloadStorageTest.Media media = DownloadStorageTest.provider(f.service);
            Files.write(local.toPath(), new byte[]{42});
            android.net.Uri saved = f.service.storage.save(local, message.files.get(0).name, new LanNode.Transfer());
            f.show();
            TaskAdapter tasks = f.activity.taskAdapter;
            View row = f.taskRow(0);
            tasks.dialog.addContentView(row, new android.view.ViewGroup.LayoutParams(-1, -2));
            View open = descendants(row).stream().filter(v -> v instanceof IconButton
                    && "打开".contentEquals(v.getContentDescription())).findFirst().orElseThrow();
            Files.delete(media.files.get(saved).toPath());
            assertTrue(open.performClick());
            assertTrue(java.util.concurrent.ForkJoinPool.commonPool().awaitQuiescence(5, TimeUnit.SECONDS));
            shadowOf(Looper.getMainLooper()).idle();
            f.awaitPages();
            assertEquals("本机已删除", ((TextView) f.taskRow(0).findViewWithTag("task-status")).getText());
            // 旧库的保存回执尚未订正时，删除提交仍须认可已复核的实物缺失。
            f.io.submit(() -> f.store.transfer(key, sender.id(), message.number, 100, "已保存"))
                    .get(5, TimeUnit.SECONDS);
            assertEquals("已保存", f.store.transfer(key).state);
            assertEquals(View.GONE, f.taskRow(0).findViewWithTag("task-actions").getVisibility());
            ((android.view.ViewGroup) row.getParent()).removeView(row);
            var db = f.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_record BEFORE INSERT ON deleted_attachments "
                    + "BEGIN SELECT RAISE(ABORT,'禁止写入'); END");
            f.service.rememberReceivedBefore(key, true);
            select(tasks, 0);
            actionState(tasks, "暂停接收", false);
            actionState(tasks, "继续接收", false);
            action(tasks, "删除记录");
            clickDialogButton("删除记录");
            settle(f.service);
            f.awaitPages();
            assertTrue(ShadowToast.getTextOfLatestToast().contains("失败 1 条"));
            assertTrue(f.service.receivedBefore.contains(key));
            assertTrue(f.service.receivedFileOperations.isEmpty());
            assertNotNull(f.store.findMessage(sender.id(), message.number, false));
            db.execSQL("DROP TRIGGER deny_record");
            assertTrue(tasks.rows.performItemClick(f.taskRow(0), 0, 0));
            UiTest.awaitFileQuery(f.activity);
            assertNotNull(text(ShadowDialog.getLatestDialog(), "重新接收"));
            clickDialogButton("删除记录");
            assertNotNull(text(ShadowDialog.getLatestDialog(), "删除 1 条附件记录？"));
            Files.write(local.toPath(), new byte[]{42});
            clickDialogButton("删除记录");
            settle(f.service);
            f.awaitPages();
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(local.toPath()));
            assertNull(f.store.findMessage(sender.id(), message.number, false));
            assertFalse(f.service.receivedBefore.contains(key));
            assertEquals(0, tasks.getCount());
        }
    }

    @Test public void mixedRecordSelectionCountsSavedAndMissingAttachmentsAcrossPages() throws Exception {
        RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0).edit()
                .putBoolean("follow_system_theme", false).putBoolean("dark_mode", true).commit();
        try (Fixture f = new Fixture()) {
            LanNode.Peer sender = peer("records", "已删除附件");
            f.contacts(sender);
            LanNode.Message batch = file(sender.id(), 64, "丢失的附件.txt", 300).message;
            batch.text = "保留配文";
            batch.state = "已收到";
            for (int i = 1; i <= 50; i++) batch.files.add(new Protocol.Attachment(i, "文件" + i, 1, 1));
            f.io.submit(() -> {
                f.store.message(sender, batch, false, false);
                for (int id : new int[]{0, 1, 50}) {
                    String key = ChatService.fileKey(sender.id(), batch.number, id, false);
                    f.store.transfer(key, sender.id(), batch.number, 0, id == 1 ? "已保存" : "本机文件已删除");
                }
            }).get(5, TimeUnit.SECONDS);
            File saved = f.service.receivedFile(sender, batch.number, batch.files.get(1));
            Files.write(saved.toPath(), new byte[]{17});
            String guest = "b".repeat(64);
            var guests = f.service.getSharedPreferences("guest_received", 0);
            assertTrue(guests.edit().putString(guest, "访客.txt").putString("meta:" + guest, "{time:100,size:1}").commit());
            f.show();
            TaskAdapter tasks = f.activity.taskAdapter;
            select(tasks, 0);
            View trash = actionState(tasks, "删除记录", true);
            select(tasks, 1);
            assertSame(trash, actionState(tasks, "选择删除方式", true));
            select(tasks, 2);
            assertTrue(tasks.next.performClick());
            f.awaitPages();
            select(tasks, 0);
            select(tasks, 1);
            View root = decor(tasks.dialog);
            measure(root, 640, 1400, true);
            assertSame(trash, actionState(tasks, "选择删除方式", true));
            assertSame(trash.getParent(), actionState(tasks, "退出多选", true).getParent());
            actionState(tasks, "暂停接收", false);
            actionState(tasks, "继续接收", true);
            assertFalse(descendants(root).stream().anyMatch(v -> v instanceof Button
                    && "删除记录".contentEquals(((Button) v).getText())));
            assertEquals(0, text(tasks.dialog, "已选 5 项").getLayout().getEllipsisCount(0));
            snapshotView(root, "transfer-record-mixed-narrow");
            action(tasks, "选择删除方式");
            assertNotNull(text(ShadowDialog.getLatestDialog(), "删除所选记录 (4)"));
            clickDialogButton("删除所选文件 (1)");
            settle(f.service);
            Dialog fileConfirm = ShadowDialog.getLatestDialog();
            assertNotNull(text(fileConfirm, "删除所选文件？"));
            assertTrue(descendants(decor(fileConfirm)).stream().anyMatch(v -> v instanceof TextView
                    && ((TextView) v).getText().toString().contains("其余 4 项将跳过。")));
            clickDialogButton("删除文件");
            settle(f.service);
            f.awaitPages();
            assertFalse(saved.exists());
            assertEquals(51, f.store.findMessage(sender.id(), batch.number, false).files.size());
            assertTrue(guests.contains(guest));
            assertEquals("本机文件已删除", f.store.incomingFile(sender.id(), batch.number, 1).state);
            select(tasks, 1);
            actionState(tasks, "暂停接收", false);
            actionState(tasks, "继续接收", false);
            select(tasks, 0);
            assertTrue(tasks.previous.performClick());
            f.awaitPages();
            select(tasks, 0);
            select(tasks, 2);
            assertSame(trash, actionState(tasks, "删除记录", true));
            action(tasks, "删除记录");
            Dialog confirm = ShadowDialog.getLatestDialog();
            assertNotNull(text(confirm, "删除 3 条附件记录？"));
            assertTrue(descendants(decor(confirm)).stream().anyMatch(v -> v instanceof TextView
                    && ((TextView) v).getText().toString().startsWith("已选 4 项，跳过 1 项。")));
            clickDialogButton("删除记录");
            settle(f.service);
            f.awaitPages();
            LanNode.Message result = f.store.findMessage(sender.id(), batch.number, false);
            assertEquals("保留配文", result.text);
            assertEquals(49, result.files.size());
            assertFalse(result.files.stream().anyMatch(file -> file.id == 0 || file.id == 50));
            assertTrue(result.files.stream().anyMatch(file -> file.id == 1));
            assertFalse(guests.contains(guest));
            assertFalse(guests.contains("meta:" + guest));
            assertTrue(f.service.receivedFileOperations.isEmpty());
        }
    }

    @Test public void outgoingDeletionKeepsReceiptAndDistinguishesLostAccess() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer target = peer("stored", "已保存设备");
            f.contacts(target);
            LanNode.Message sent = file(target.id(), 102, "原件.txt", 100).message;
            sent.outgoing = true;
            File local = new File(f.service.getFilesDir(), "原件.txt");
            Files.write(local.toPath(), new byte[]{1});
            sent.localPaths.add(local.getAbsolutePath());
            FileFeaturesTest.Docs docs = FileFeaturesTest.provider(f.service);
            docs.forbidMainQueries = true;
            android.net.Uri tree = DocumentsContract.buildTreeDocumentUri("feiq.documents", "root");
            f.service.getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            String subdir = docs.createDocument("root", DocumentsContract.Document.MIME_TYPE_DIR, "相册");
            String id = docs.createDocument(subdir, "text/plain", "外部.txt");
            sent.files.add(new Protocol.Attachment(2, "外部.txt", 1, 1));
            sent.files.get(1).relativePath = "测试接收目录/相册/外部.txt";
            sent.localPaths.add("uri:" + DocumentsContract.buildDocumentUriUsingTree(tree, id));
            String single = docs.createDocument("root", "text/plain", "单文件.txt");
            android.net.Uri document = DocumentsContract.buildDocumentUri("feiq.documents", single);
            f.service.getContentResolver().takePersistableUriPermission(document, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            sent.files.add(new Protocol.Attachment(3, "单文件.txt", 1, 1));
            sent.localPaths.add("uri:" + document);
            f.io.submit(() -> {
                f.store.message(target, sent, false, false);
                for (Protocol.Attachment file : sent.files) {
                    String key = ChatService.fileKey(target.id(), sent.number, file.id, true);
                    f.store.transfer(key, target.id(), sent.number, 100, "对方已校验保存");
                }
            }).get(5, TimeUnit.SECONDS);
            f.show();
            TaskAdapter tasks = f.activity.taskAdapter;
            text(tasks.dialog, "已完成").performClick();
            assertEquals(3, tasks.getCount());
            String receipt = "100% · 对方已保存";
            assertEquals(receipt, ((TextView) f.taskRow(0).findViewWithTag("task-status")).getText());
            Files.delete(local.toPath());
            docs.deny = true;
            f.activity.transferTasksUi.taskActions(tasks.items.get(0));
            awaitFileQuery(f.activity);
            Dialog missingActions = ShadowDialog.getLatestDialog();
            assertNotNull(text(missingActions, "删除记录"));
            missingActions.dismiss();
            f.activity.loadTaskRows();
            f.awaitPages();
            assertEquals("本机已删除 · " + receipt, ((TextView) f.taskRow(0).findViewWithTag("task-status")).getText());
            assertEquals("原文件不可用 · " + receipt, ((TextView) f.taskRow(1).findViewWithTag("task-status")).getText());
            Files.write(local.toPath(), new byte[]{1});
            docs.deny = false;
            docs.missingResponse = 3;
            docs.deleteDocument(id);
            docs.deleteDocument(subdir);
            docs.deleteDocument(single);
            f.activity.loadTaskRows();
            f.awaitPages();
            assertEquals(receipt, ((TextView) f.taskRow(0).findViewWithTag("task-status")).getText());
            assertEquals("本机已删除 · " + receipt, ((TextView) f.taskRow(1).findViewWithTag("task-status")).getText());
            assertEquals("本机已删除 · " + receipt, ((TextView) f.taskRow(2).findViewWithTag("task-status")).getText());
            assertTrue(tasks.count.getText().toString().contains("3 个已完成"));
            View root = decor(tasks.dialog);
            measure(root, 786, 1500, true);
            snapshotView(root, "transfer-deleted-source");
            assertEquals("对方已校验保存", f.store.transfer(ChatService.fileKey(target.id(), 102, 2, true)).state);
            select(tasks, 0);
            actionState(tasks, "删除记录", true);
            actionState(tasks, "暂停接收", false);
            actionState(tasks, "继续接收", false);
            select(tasks, 1);
            select(tasks, 2);
            shadowOf(Looper.getMainLooper()).idle();
            measure(root, 640, 1400, true);
            actionState(tasks, "删除记录", true);
            assertEquals(0, text(tasks.dialog, "已选 3 项").getLayout().getEllipsisCount(0));
            snapshotView(root, "transfer-record-sent-narrow");
            action(tasks, "删除记录");
            assertNotNull(text(ShadowDialog.getLatestDialog(), "删除 3 条附件记录？"));
            f.service.getContentResolver().releasePersistableUriPermission(document, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            clickDialogButton("删除记录");
            settle(f.service);
            f.awaitPages();
            LanNode.Message remaining = f.store.findMessage(target.id(), 102, true);
            assertTrue(remaining.files.isEmpty());
            assertEquals(sent.text, remaining.text);
            assertTrue(remaining.localPaths.isEmpty());
            assertArrayEquals(new byte[]{1}, Files.readAllBytes(local.toPath()));
        }
    }

    @Test public void filteredAndOffPageMissingFilesUpdateProgressAndSelection() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Peer sender = peer("filtered-missing", "筛选缺失");
            f.contacts(sender);
            LanNode.Message batch = file(sender.id(), 106, "首项.txt", 400).message;
            batch.state = "已保存";
            for (int i = 1; i <= 50; i++) batch.files.add(new Protocol.Attachment(i, "附件" + i, 1, 1));
            f.io.submit(() -> {
                f.store.message(sender, batch, false, false);
                for (Protocol.Attachment item : batch.files) {
                    f.store.transfer(ChatService.fileKey(sender.id(), batch.number, item.id, false),
                            sender.id(), batch.number, 100, "已保存");
                    Files.write(f.service.receivedFile(sender, batch.number, item).toPath(), new byte[]{7});
                }
                return null;
            }).get(5, TimeUnit.SECONDS);
            String firstKey = ChatService.fileKey(sender.id(), batch.number, 0, false);
            f.service.fileProgress.put(firstKey, new ChatService.FileProgress(100, "已保存", null));
            f.show();
            TaskAdapter tasks = f.activity.taskAdapter;
            text(tasks.dialog, "已完成").performClick();
            f.awaitPages();
            Files.delete(f.service.receivedFile(sender, batch.number, batch.files.get(0)).toPath());
            f.activity.loadTaskRows();
            f.awaitPages();
            settle(f.service);
            assertEquals("被筛选移除的项仍显示已保存", "本机文件已删除", f.service.fileProgress.get(firstKey).state);
            assertEquals("本机文件已删除", f.store.transfer(firstKey).state);
            assertTrue(tasks.items.stream().noneMatch(item -> item.file.id == 0));
            descendants(decor(tasks.dialog)).stream().filter(view -> view instanceof Button
                    && "全部".contentEquals(((Button) view).getText())).findFirst().orElseThrow().performClick();
            f.awaitPages();
            assertEquals(0, tasks.filter);
            assertEquals("全部筛选未恢复首项的位置", 1, tasks.items.get(1).file.id);
            select(tasks, 1);
            actionState(tasks, "删除文件", true);
            assertTrue(tasks.next.performClick());
            f.awaitPages();
            Files.delete(f.service.receivedFile(sender, batch.number, batch.files.get(1)).toPath());
            f.activity.loadTaskRows();
            f.awaitPages();
            settle(f.service);
            actionState(tasks, "删除记录", true);
            assertEquals(1, tasks.page);
            assertNotNull(text(tasks.dialog, "已选 1 项"));
        }
    }

    @Test public void webpUsesVisibleRowsOnlyAndDropsObsoleteDecodes() throws Exception {
        for (boolean dark : new boolean[]{false, true}) {
            RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0).edit()
                    .putBoolean("dark_mode", dark).commit();
            try (Fixture f = new Fixture()) {
                f.show();
                File folder = new File(f.service.getFilesDir(), "offers/" + UUID.randomUUID());
                assertTrue(folder.mkdirs());
                File image = new File(folder, "图片 English.webp");
                Bitmap bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
                bitmap.eraseColor(Color.GREEN);
                try (FileOutputStream output = new FileOutputStream(image)) {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 100, output));
                } finally {
                    bitmap.recycle();
                }
                List<ChatStore.FileTask> items = new ArrayList<>();
                for (int i = 0; i < 42; i++) {
                    ChatStore.FileTask item = file("device:images", i + 1, "中文 English 长文件名-" + i + ".WEBP", i);
                    item.message.outgoing = true;
                    item.message.localPaths.add(image.getAbsolutePath());
                    items.add(item);
                }
                ChatStore.FileTask missing = file("device:images", 50, "失效.mp4", 50);
                missing.message.outgoing = true;
                missing.message.localPaths.add(new File(folder, "失效.mp4").getAbsolutePath());
                items.add(missing);
                TaskAdapter tasks = f.activity.taskAdapter;
                ThreadPoolExecutor worker = (ThreadPoolExecutor) field(f.activity.media, "worker");
                CountDownLatch release = new CountDownLatch(1);
                worker.submit(() -> release.await(10, TimeUnit.SECONDS));
                View root = decor(tasks.dialog);
                try {
                    f.rows(items.toArray(new ChatStore.FileTask[0]));
                    measure(root, 786, 1500, true);
                    shadowOf(Looper.getMainLooper()).idle();
                    assertEquals(1, worker.getQueue().size());
                    assertTrue(icon(tasks, 0).getDrawable() instanceof FileBadge.TileDrawable);
                    tasks.rows.setSelection(41);
                    measure(root, 786, 1500, true);
                    shadowOf(Looper.getMainLooper()).idle();
                    assertEquals(1, worker.getQueue().size());
                } finally {
                    release.countDown();
                }
                awaitImages(tasks, worker);
                int last = tasks.getCount() - 1 - tasks.rows.getFirstVisiblePosition();
                assertTrue(icon(tasks, last).getDrawable() instanceof FileBadge.TileDrawable);
                assertTrue(icon(tasks, last - 1).getDrawable() instanceof BitmapDrawable);
                for (int start : new int[]{28, 19, 10, 0}) {
                    tasks.rows.setSelection(start);
                    measure(root, 786, 1500, true);
                    awaitImages(tasks, worker);
                    assertTrue(icon(tasks, 0).getDrawable() instanceof BitmapDrawable);
                }
                Map<?, ?> recent = (Map<?, ?>) field(tasks.thumbnails, "recent");
                assertTrue(recent.size() <= 24);
                select(tasks, 0);
                select(tasks, 2);
                measure(root, 786, 1500, true);
                assertNotNull(text(tasks.dialog, "已选 2 项"));
                assertTrue(((CheckBox) tasks.rows.getChildAt(0).findViewWithTag("task-check")).isChecked());
                snapshotView(root, "transfer-selected-" + (dark ? "dark" : "light"));
                View first = tasks.rows.getChildAt(0);
                assertSame(first, tasks.getView(tasks.getCount() - 1, first, tasks.rows));
                assertTrue(icon(tasks, 0).getDrawable() instanceof FileBadge.TileDrawable);
                tasks.dialog.dismiss();
                shadowOf(Looper.getMainLooper()).idle();
                assertTrue(recent.isEmpty());
                assertFalse(tasks.selected.active());
            }
        }
    }

    private static ImageView icon(TaskAdapter tasks, int index) {
        return tasks.rows.getChildAt(index).findViewWithTag("task-icon");
    }

    private static void awaitImages(TaskAdapter tasks, ThreadPoolExecutor worker) throws Exception {
        shadowOf(Looper.getMainLooper()).idle();
        for (int i = 0; i <= tasks.rows.getChildCount(); i++) {
            worker.submit(() -> { }).get(10, TimeUnit.SECONDS);
            shadowOf(Looper.getMainLooper()).idle();
            if (field(tasks.thumbnails, "running") == null) return;
        }
        fail("可见行解码未结束");
    }
}
