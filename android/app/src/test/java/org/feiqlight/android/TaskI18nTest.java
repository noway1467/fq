package org.feiqlight.android;

import android.app.Dialog;
import android.content.ClipboardManager;
import android.view.View;
import android.widget.TextView;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;
import java.io.File;
import java.util.Collections;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, qualifiers = "w393dp-h750dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public final class TaskI18nTest {
    @Test public void fileMenusKeepNamesThatLookLikeCommandsOrTranslations() throws Exception {
        try (TaskSourceTest.Fixture f = new TaskSourceTest.Fixture()) {
            I18n.setLanguage(I18n.EN);
            for (String name : new String[]{"设置", "A 等 个文件", "报告 等 3 个文件", "报告 · 设置"}) {
                f.activity.fileActionsUi.sentFileActions(null, name, null, null, 0);
                Dialog menu = ShadowDialog.getLatestDialog();
                assertNull(menu.getWindow().getDecorView().findViewWithTag("settings-full-page"));
                assertTrue(name, GuestRecoveryTest.hasText(menu, name));
                GuestRecoveryTest.findButton(menu, "Copy Name").performClick();
                ClipboardManager clipboard = f.activity.getSystemService(ClipboardManager.class);
                assertEquals(name, clipboard.getPrimaryClip().getItemAt(0).getText().toString());
            }
        } finally {
            I18n.setLanguage(I18n.ZH);
        }
    }

    @Test public void resumedVerificationStaysActiveUntilSave() {
        String checking = "正在校验 45%";
        assertTrue(new TaskPageQuery("", "", 1, 0).matchesState(checking));
        assertFalse(new TaskPageQuery("", "", 2, 0).matchesState(checking));
        assertFalse(new TaskPageQuery("", "", 1, 0).matchesState("连接中断 · 点击重试"));
    }

    @Test public void displayLabelsPreserveStoredStageAndKeepPausePending() throws Exception {
        try (TaskSourceTest.Fixture f = new TaskSourceTest.Fixture()) {
            ChatStore.FileTask row = TaskSourceTest.file("device:label", 88, "中文 English.txt", 100);
            for (String phase : new String[]{"连接中", "接收中", "保存中"}) {
                String state = phase + " · 点击取消";
                ChatService.FileProgress progress = new ChatService.FileProgress(30, state, new LanNode.Transfer());
                assertEquals("30% · " + phase, f.activity.taskLabel(row, state, progress));
                assertEquals(state, progress.displayStage(state));
            }
            row.message.outgoing = true;
            String[] raw = {"传输中断或保存确认未送达", "传输中断或保存确认未送达", "已发送，等待校验保存",
                    "重新发送完毕，等待校验保存", "重新发送中断，保留上次结果", "对方已暂停"};
            String[] labels = {"传输中断", "待对方确认", "等待对方保存", "重发待确认", "重发中断", "对方已暂停"};
            for (int index = 0; index < raw.length; index++) {
                int percent = index == 0 ? 99 : 100;
                ChatService.FileProgress p = new ChatService.FileProgress(percent, raw[index], null);
                assertEquals(percent + "% · " + labels[index], f.activity.taskLabel(row, p.state, p));
                assertEquals(raw[index], p.state);
            }
            assertTrue(new TaskPageQuery("", "", 2, 0).matchesState("对方已暂停"));
            assertFalse(TransferBatchActions.isFailedRetryableOutgoing(row, "对方已暂停"));
        }
    }

    @Test public void englishTaskMetaWrapsAndMatchesLocalizedSourceSearch() throws Exception {
        TimeZone previous = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
        try {
            RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0)
                    .edit().putString(I18n.KEY, I18n.EN).commit();
            AtomicLong now = new AtomicLong(TaskSourceTest.time("2026-11-26 14:00"));
            try (TaskSourceTest.Fixture f = new TaskSourceTest.Fixture()) {
                I18n.setLanguage(I18n.EN);
                LanNode.Peer peer = TaskSourceTest.peer("en-peer", "Laptop");
                f.contacts(peer);
                f.show();
                TaskSourceTest.setField(f.adapter(), "clock", (java.util.function.LongSupplier) now::get);

                ChatStore.FileTask guest = sizedFile("guest", 1, "archive.zip", 1572864L,
                        TaskSourceTest.time("2026-11-25 08:05"));
                guest.guestFile = new File(f.service.getFilesDir(), "guest-demo.zip");
                guest.stored = true;

                ChatStore.FileTask outgoing = sizedFile(peer.id(), 2, "slides.pdf", 2048L,
                        TaskSourceTest.time("2026-11-26 09:10"));
                outgoing.message.outgoing = true;

                ChatStore.FileTask removed = sizedFile("device:gone-peer", 3, "old.log", 512L,
                        TaskSourceTest.time("2026-11-26 09:00"));

                f.rows(guest, outgoing, removed);

                TextView guestMeta = f.taskRow(0).findViewWithTag("task-meta");
                assertEquals("From Web Guest · 1.5 MB · 11-25 08:05", guestMeta.getText().toString());
                assertFullyVisible(guestMeta, f.activity.dp(96));

                TextView outMeta = f.taskRow(1).findViewWithTag("task-meta");
                assertEquals("To Laptop · 2.0 KB · 09:10", outMeta.getText().toString());
                ChatService.FileProgress moving = new ChatService.FileProgress(45, "接收中 · 点击取消", 0, null);
                moving.waitingForData = true;
                TextView waiting = f.taskRow(2).findViewWithTag("task-status");
                waiting.setText(f.activity.taskLabel(removed, moving.state, moving));
                assertTrue(waiting.getText().toString().contains("Waiting for data"));
                assertFalse(waiting.getText().toString().contains("Click to cancel"));
                assertFullyVisible(waiting, f.activity.dp(96));

                f.state(removed, 100, "正在校验 45%", null);
                TextView status = f.taskRow(2).findViewWithTag("task-status");
                assertEquals("100% · Verifying 45%", status.getText().toString());
                f.service.transfers.resumed.add("saved", true);
                f.service.transfers.resumed.add("failed", false);
                f.rows(guest, outgoing, removed);
                assertTrue(f.activity.taskAdapter.count.getText().toString().contains("Received 0 / 2 · Failed 1"));

                List<String> sources = TaskSourceTest.sourceNames(f.sources());
                assertTrue("来源栏应显示英文 Web Guest: " + sources, sources.contains("Web Guest"));
                assertTrue("来源栏应显示英文 Removed device: " + sources, sources.contains("Removed device"));

                f.search("Web Guest");
                assertEquals(Collections.singletonList("archive.zip"), TaskSourceTest.fileNames(f.adapter()));
                assertTrue(f.activity.taskAdapter.count.getText().toString().startsWith("1 file · "));

                f.search("Removed device");
                assertEquals(Collections.singletonList("old.log"), TaskSourceTest.fileNames(f.adapter()));
            }
        } finally {
            RuntimeEnvironment.getApplication().getSharedPreferences("settings", 0)
                    .edit().remove(I18n.KEY).commit();
            I18n.setLanguage(I18n.ZH);
            TimeZone.setDefault(previous);
        }
    }

    private static void assertFullyVisible(TextView label, int width) {
        label.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        label.layout(0, 0, width, label.getMeasuredHeight());
        int last = label.getLineCount() - 1;
        assertTrue("窄屏应换行", last > 0);
        assertEquals(0, label.getLayout().getEllipsisCount(last));
        assertEquals(label.length(), label.getLayout().getLineEnd(last));
        assertTrue(label.getLayout().getLineBottom(last) <= label.getHeight() - label.getTotalPaddingTop());
    }

    private static ChatStore.FileTask sizedFile(String peer, long packet, String name, long size, long time) {
        LanNode.Message message = new LanNode.Message();
        message.number = packet;
        message.time = time;
        message.text = "[文件] " + name;
        message.state = "已收到";
        Protocol.Attachment attachment = new Protocol.Attachment(0, name, size, 1);
        message.files.add(attachment);
        return new ChatStore.FileTask(peer, message, attachment);
    }
}
