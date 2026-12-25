package org.feiqlight.android;

import android.text.TextUtils;
import android.widget.TextView;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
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
                assertEquals(2, guestMeta.getMaxLines());
                assertEquals(TextUtils.TruncateAt.END, guestMeta.getEllipsize());

                TextView outMeta = f.taskRow(1).findViewWithTag("task-meta");
                assertEquals("To Laptop · 2.0 KB · 09:10", outMeta.getText().toString());

                List<String> sources = TaskSourceTest.sourceNames(f.sources());
                assertTrue("来源栏应显示英文 Web Guest: " + sources, sources.contains("Web Guest"));
                assertTrue("来源栏应显示英文 Removed device: " + sources, sources.contains("Removed device"));

                f.search("Web Guest");
                assertEquals(Collections.singletonList("archive.zip"), TaskSourceTest.fileNames(f.adapter()));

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
