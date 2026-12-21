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

    private static void action(TaskAdapter tasks, String name) {
        View action = descendants(decor(tasks.dialog)).stream().filter(v -> v instanceof IconButton
                && name.equals(v.getContentDescription()) && v.getVisibility() == View.VISIBLE)
                .findFirst().orElseThrow(() -> new AssertionError("未找到多选图标 " + name));
        assertEquals(name, action.getTooltipText());
        assertTrue(action.isEnabled());
        assertTrue(action.performClick());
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
                clickDialogButton("暂停当前列表中的接收");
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
            assertTrue(tasks.next.performClick());
            f.awaitPages();
            select(tasks, 2);
            assertNotNull(text(tasks.dialog, "已选 2 项"));
            assertTrue(tasks.previous.performClick());
            f.awaitPages();
            assertTrue(((CheckBox) f.taskRow(0).findViewWithTag("task-check")).isChecked());
            assertFalse(((CheckBox) f.taskRow(1).findViewWithTag("task-check")).isChecked());
            assertEquals(View.GONE, f.taskRow(0).findViewWithTag("task-actions").getVisibility());
            action(tasks, "暂停接收");
            settle(f.service);
            for (int id : new int[]{0, 52}) assertEquals("已暂停", f.service.progress(sender.id(), 32, id, false).state);
            assertEquals("排队中", f.service.progress(sender.id(), 32, 1, false).state);
            assertFalse(tasks.selected.active());
            // 占满接收并发，继续后核对手动队列，避免触发真实网络。
            f.service.activeReceives.put("other", new ChatService.ReceiveRequest(sender, 77, batch.files.get(1)));
            select(tasks, 0);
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
            select(tasks, 1);
            action(tasks, "继续接收");
            assertTrue(tasks.selected.active());
            assertEquals("所选任务中没有可继续的接收", ShadowToast.getTextOfLatestToast());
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
            action(tasks, "删除文件");
            settle(f.service);
            clickDialogButton("取消");
            assertTrue(tasks.selected.active());
            assertTrue(received.get(0).exists());
            action(tasks, "删除文件");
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
            action(tasks, "删除文件");
            settle(f.service);
            clickDialogButton("删除文件");
            settle(f.service);
            assertFalse(second.exists());
            assertTrue(f.service.receivedFileOperations.isEmpty());
            assertEquals(3, f.store.findMessage(sender.id(), 89, false).files.size());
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
            String receipt = "100% · 对方已校验保存";
            assertEquals(receipt, ((TextView) f.taskRow(0).findViewWithTag("task-status")).getText());
            Files.delete(local.toPath());
            docs.deny = true;
            f.activity.loadTaskRows();
            f.awaitPages();
            assertEquals("本机已删除 · " + receipt, ((TextView) f.taskRow(0).findViewWithTag("task-status")).getText());
            assertEquals("原文件不可用 · " + receipt, ((TextView) f.taskRow(1).findViewWithTag("task-status")).getText());
            Files.write(local.toPath(), new byte[]{1});
            docs.deny = false;
            docs.deleteDocument(id);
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
