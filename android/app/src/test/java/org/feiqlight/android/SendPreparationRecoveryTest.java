package org.feiqlight.android;

import android.net.Uri;
import android.os.Looper;
import android.os.SystemClock;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.widget.TextView;
import java.io.*;
import java.lang.reflect.*;
import java.nio.file.Files;
import java.net.Socket;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
public final class SendPreparationRecoveryTest {
    private static final byte[] CONTENT = "切网后仍发给同一联系人 English 😀".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    static void waitFor(ChatService service, BooleanSupplier done) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (!done.getAsBoolean() && System.nanoTime() < end) {
            service.io.submit(() -> {}).get(3, TimeUnit.SECONDS);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
            Thread.sleep(10);
        }
        assertTrue("等待恢复状态超时：" + service.transferOutcome, done.getAsBoolean());
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    static final class Fixture implements AutoCloseable {
        final ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        final ChatService service = controller.get();
        final BlockingQueue<LanNode.Message> inbox = new LinkedBlockingQueue<>();
        final List<String> errors = new CopyOnWriteArrayList<>();
        final LanNode local, remote;
        final LanNode.Peer target;
        final Uri uri = Uri.parse("content://recovery-fixture/source.txt");
        volatile boolean canRead = true;
        int network;

        Fixture() throws Exception {
            service.io.submit(() -> {}).get();
            service.getSharedPreferences("settings", 0).edit().putBoolean(ReceivedStorage.AUTO_RETRY, true)
                    .putBoolean(ReceivedStorage.AUTO, false).commit();
            service.observers.add(new ChatService.Observer() {
                public void changed() { }
                public void error(String value) { errors.add(value); }
            });
            local = new LanNode(TestPorts.chat(), true, "local", "test", "本机", "", new LanNode.Listener() {
                public void peersChanged() { service.requestPublish(); }
                public void networkReset() { service.main.post(() -> service.preparations.networkReset()); }
                public boolean commitOutgoing(LanNode.Peer peer, LanNode.Message message) throws IOException {
                    return service.transfers.commitOutgoing(peer, message, service.connectionEpoch());
                }
                public void error(String value) { }
                public void message(LanNode.Peer peer, LanNode.Message message, boolean update) {
                    service.incoming(peer, message, update);
                }
            });
            remote = new LanNode(TestPorts.chat(), true, "remote", "test", "同一联系人", "", new LanNode.Listener() {
                public void peersChanged() { }
                public void error(String value) { }
                public void message(LanNode.Peer peer, LanNode.Message message, boolean update) {
                    if (!message.outgoing && !update) inbox.add(message);
                }
            });
            TlsFilePeer.enable(local);
            TlsFilePeer.enable(remote);
            local.setDeviceId("1".repeat(32));
            remote.setDeviceId("2".repeat(32));
            service.node = local;
            local.start();
            target = new LanNode.Peer(LanNode.endpoint("127.0.0.1:" + TestPorts.chat()),
                    "remote", "test", "同一联系人", "");
            target.deviceId = "2".repeat(32);
            target.fingerprint = remote.security().fingerprint;
            local.security().ensureTrusted(target.deviceId, target.fingerprint, target.name);
            remote.security().ensureTrusted("1".repeat(32), local.security().fingerprint, "本机");
            File source = new File(service.getFilesDir(), "recovery-source.txt");
            Files.write(source.toPath(), CONTENT);
            android.content.ContentProvider provider = new android.content.ContentProvider() {
                public boolean onCreate() { return true; }
                public android.database.Cursor query(Uri value, String[] columns,
                        String selection, String[] args, String order) { return null; }
                @Override public android.os.ParcelFileDescriptor openFile(Uri value, String mode)
                        throws FileNotFoundException {
                    if (!canRead) throw new SecurityException("测试来源已撤回授权");
                    return android.os.ParcelFileDescriptor.open(source, android.os.ParcelFileDescriptor.MODE_READ_ONLY);
                }
                public String getType(Uri value) { return "text/plain"; }
                public Uri insert(Uri value, android.content.ContentValues values) {
                    throw new UnsupportedOperationException();
                }
                public int update(Uri value, android.content.ContentValues values, String where, String[] args) {
                    return 0;
                }
                public int delete(Uri value, String where, String[] args) { return 0; }
            };
            android.content.pm.ProviderInfo info = new android.content.pm.ProviderInfo();
            info.authority = uri.getAuthority();
            info.exported = info.grantUriPermissions = true;
            provider.attachInfo(service, info);
            // 用真实文件描述符同时覆盖openInputStream和可取消的openAssetFileDescriptor入口。
            org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(info.authority, provider);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }

        void enqueue() throws Exception {
            service.sendFiles(target, Collections.singletonList(uri));
            waitFor(service, () -> !service.preparations.capturing());
        }

        void switchNetwork() throws Exception {
            Object discovery = field(local, "discovery");
            Method switchNetwork = discovery.getClass().getDeclaredMethod("switchNetwork", Object.class);
            switchNetwork.setAccessible(true);
            switchNetwork.invoke(discovery, "loopback-network-" + ++network);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
        }

        void online() throws Exception {
            remote.start();
            local.probe(LanNode.endpoint("127.0.0.1:" + remote.port()));
            waitFor(service, () -> local.peers().stream().anyMatch(p -> p.online && "2".repeat(32).equals(p.deviceId)));
        }

        @Override public void close() {
            controller.destroy();
            local.close();
            remote.close();
        }
    }

    @Test public void resumeUnsubmittedFilesAfterTwoInvitations() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            f.service.getSharedPreferences("settings", 0).edit().putBoolean(ReceivedStorage.AUTO_RETRY, false).commit();
            android.database.sqlite.SQLiteDatabase db = f.service.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_third BEFORE INSERT ON messages WHEN NEW.outgoing=1 AND "
                    + "(SELECT COUNT(*) FROM messages WHERE outgoing=1)=2 BEGIN SELECT RAISE(ABORT,'第三批失败'); END");
            List<Uri> uris = new ArrayList<>();
            for (int i = 0; i < 100; i++) uris.add(Uri.withAppendedPath(f.uri, i + ".txt"));
            f.service.sendFiles(f.local.peers().get(0), uris);
            waitFor(f.service, () -> f.service.preparations.preparing.stream().anyMatch(item -> item.awaitingContinue)
                    && f.service.queuedTransfers() == 1);
            SendPreparationQueue.Preparation item = f.service.preparations.preparing.get(0);
            assertEquals(40, item.submitted);
            db.execSQL("DROP TRIGGER deny_third");
            f.service.preparations.continueRemaining(item);
            f.service.preparations.continueRemaining(item);
            waitFor(f.service, () -> f.inbox.size() == 5 && f.service.preparations.preparing.isEmpty());
            assertEquals(100, f.inbox.stream().mapToInt(row -> row.files.size()).sum());
            assertEquals(5, f.inbox.stream().map(row -> row.number).distinct().count());
            assertEquals(100, item.submitted);
        }
    }

    @Test public void outgoingHistoryFailureBlocksTextAndAttachmentUntilRetry() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            LanNode.Peer peer = f.local.peers().get(0);
            File source = new File(f.service.getFilesDir(), "recovery-source.txt");
            android.database.sqlite.SQLiteDatabase db = f.service.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_out BEFORE INSERT ON messages WHEN NEW.outgoing=1 "
                    + "BEGIN SELECT RAISE(ABORT,'模拟发送记录写入失败'); END");
            assertThrows(IOException.class, () -> f.local.sendMessage(peer, "文字", Collections.emptyList()));
            assertThrows(IOException.class, () -> f.local.sendMessage(peer, "配文", Collections.singletonList(source)));
            assertEquals(0, f.local.pendingMessageCount());
            assertTrue(f.inbox.isEmpty());
            assertTrue(f.service.store.history(peer.id()).isEmpty());
            db.execSQL("DROP TRIGGER deny_out");
            LanNode.Message sent = f.local.sendMessage(peer, "配文", Collections.singletonList(source));
            waitFor(f.service, () -> f.inbox.size() == 1 && f.local.pendingMessageCount() == 0);
            assertEquals(1, f.service.store.history(peer.id()).size());
            assertEquals(sent.number, f.inbox.element().number);
        }
    }

    @Test public void offlineSwitchAndNewAddressSendOneFileWithoutReselecting() throws Exception {
        try (Fixture f = new Fixture()) {
            f.enqueue();
            assertEquals("等待上线自动发送", f.service.preparing(f.target.id()).get(0).state);
            assertFalse(f.service.busy());
            assertFalse("离线等待不能安排周期性唤醒", (boolean) field(f.service.preparations.recovery, "scheduled"));
            assertTrue(f.service.store.history(f.target.id()).isEmpty());
            f.switchNetwork();
            assertEquals(1, f.service.preparing(f.target.id()).size());
            f.online();
            waitFor(f.service, () -> !f.inbox.isEmpty() && f.service.preparing(f.target.id()).isEmpty());
            LanNode.Message message = f.inbox.remove();
            File saved = new File(f.service.getFilesDir(), "received.txt");
            f.remote.receiveFile(f.remote.peers().get(0), message.number, message.files.get(0),
                    saved, new LanNode.Transfer(), null);
            assertArrayEquals(CONTENT, Files.readAllBytes(saved.toPath()));
            f.service.preparations.startNext();
            assertNull("恢复后重复发送", f.inbox.poll(250, TimeUnit.MILLISECONDS));
            assertTrue("切网不应报告信任已撤销：" + f.errors, f.errors.isEmpty());
        }
    }

    @Test public void exhaustedAttemptsWaitForPresenceAndBackoffUsesDeadline() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            SendPreparationQueue.Preparation item =
                    new SendPreparationQueue.Preparation(f.service, f.target, "等待重试", 1);
            f.service.preparations.preparing.add(item);
            SendPreparationRecovery recovery = f.service.preparations.recovery;
            assertTrue(recovery.ready(item));
            item.attempts = 4;
            item.nextAttempt = SystemClock.elapsedRealtime() + 15000;
            assertFalse(recovery.ready(item));
            assertFalse((boolean) field(recovery, "scheduled"));
            recovery.peersChanged(f.local, Collections.emptyMap());
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse(item.lastOnline);
            LanNode.Peer live = f.local.peers().get(0);
            recovery.peersChanged(f.local, Collections.singletonMap(live.id(), live));
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(0, item.attempts);
            item.attempts = 1;
            item.nextAttempt = SystemClock.elapsedRealtime() + 5000;
            assertFalse(recovery.ready(item));
            assertTrue((boolean) field(recovery, "scheduled"));
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2100));
            assertTrue("不能用固定两秒反复唤醒", (boolean) field(recovery, "scheduled"));
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3000));
            assertFalse((boolean) field(recovery, "scheduled"));
        }
    }

    @Test public void temporaryImagesAndTextSurviveGrantLossAndTwoNetworkChanges() throws Exception {
        try (Fixture f = new Fixture(); TlsInbox other = new TlsInbox()) {
            f.target.endpoint = LanNode.endpoint("127.0.0.1:" + f.local.port());
            java.util.concurrent.atomic.AtomicInteger released = new java.util.concurrent.atomic.AtomicInteger();
            assertTrue(f.service.sendKeyboardImage(f.target, f.uri, "image/png", released::incrementAndGet));
            waitFor(f.service, () -> released.get() == 1 && !f.service.busy());
            f.target.endpoint = other.peer.endpoint;
            f.enqueue();
            f.service.send(f.target, "图文同时等待", ok -> assertTrue(ok));
            f.canRead = false;
            waitFor(f.service, () -> f.service.store.history(f.target.id()).size() == 1);
            assertEquals(2, f.service.preparing(f.target.id()).size());
            assertTrue(f.service.preparing(f.target.id()).stream().allMatch(item -> item.attempts == 0));
            assertEquals(2 * CONTENT.length, f.service.preparations.capturedBytes.get());
            f.switchNetwork();
            f.switchNetwork();
            f.online();
            waitFor(f.service, () -> f.inbox.size() == 3 && f.service.preparing(f.target.id()).isEmpty());
            Set<Long> packets = new HashSet<>();
            int images = 0;
            for (LanNode.Message message : f.inbox) {
                assertTrue(packets.add(message.number));
                if (message.files.isEmpty()) assertEquals("图文同时等待", message.text);
                else {
                    File saved = new File(f.service.getFilesDir(), "verified-" + images++);
                    f.remote.receiveFile(f.remote.peers().get(0), message.number, message.files.get(0), saved,
                            new LanNode.Transfer(), null);
                    assertArrayEquals(CONTENT, Files.readAllBytes(saved.toPath()));
                }
            }
            assertEquals(2, images);
            assertNull(other.sender);
            assertTrue(f.errors.toString(), f.errors.isEmpty());
            assertEquals(0, f.service.preparations.capturedBytes.get());
        }
    }

    @Test public void lostGrantIsActionableAndNoticeEndsWithPageNetworkOrNewTask() throws Exception {
        try (Fixture f = new Fixture()) {
            f.service.active(f.target.id());
            f.canRead = false;
            f.enqueue();
            waitFor(f.service, () -> f.service.transferStatus().contains("重新选择") && f.service.preparing(f.target.id()).isEmpty());
            assertEquals(0, f.service.directory("offers").list().length);
            f.service.transfers.dismissOutcome();
            assertEquals("", f.service.transferStatus());
            long oldPage = f.service.transfers.dismissOutcome();
            f.service.active("");
            f.service.active("其他联系人");
            f.service.transfers.completeOutcome(oldPage, f.target.id(), "迟到的失败");
            assertEquals("", f.service.transferStatus());
            f.service.active(f.target.id());
            f.enqueue();
            waitFor(f.service, () -> !f.service.transferStatus().isEmpty());
            f.switchNetwork();
            assertEquals("", f.service.transferStatus());
            f.enqueue();
            waitFor(f.service, () -> !f.service.transferStatus().isEmpty());
            f.service.send(f.target, "下一条正常消息", ok -> assertTrue(ok));
            assertEquals("", f.service.transferStatus());
        }
    }

    @Test public void unavailableNodeAndCommitInSameEpochCanDeferButLocalFailuresStop() throws Exception {
        try (Fixture f = new Fixture()) {
            SendPreparationQueue.Preparation p = new SendPreparationQueue.Preparation(f.service, f.target, "图片", 1);
            Field available = LanNode.class.getDeclaredField("networkAvailable");
            available.setAccessible(true);
            available.setBoolean(f.local, false);
            IOException unavailable = assertThrows(IOException.class, f.service::requireNode);
            assertTrue(f.service.preparations.recovery.defer(p, unavailable));
            available.setBoolean(f.local, true);
            Field udp = LanNode.class.getDeclaredField("udp");
            udp.setAccessible(true);
            Object socket = udp.get(f.local);
            try {
                udp.set(f.local, null);
                LanNode.Transfer task = new LanNode.Transfer();
                assertTrue(f.service.preparations.recovery.defer(p,
                        assertThrows(IOException.class, () -> f.local.awaitSendSlot(task))));
                File image = new File(f.service.getFilesDir(), "recovery-source.txt");
                assertTrue(f.service.preparations.recovery.defer(p, assertThrows(IOException.class,
                        () -> f.local.sendFiles(f.target, Collections.singletonList(image), Collections.emptyMap(), task))));
            } finally { udp.set(f.local, socket); }
            assertFalse(f.service.preparations.recovery.defer(p, new SecureIdentity.TrustException("证书拒绝")));
            assertFalse(f.service.preparations.recovery.defer(p, new FileNotFoundException()));
            p.submitted = 1;
            assertFalse(f.service.preparations.recovery.defer(p, unavailable));
        }
    }

    @Test public void offlineQuotaAndCancellationReleaseUnpublishedBytesAndGrants() throws Exception {
        try (Fixture f = new Fixture()) {
            long occupied = SendDocumentBatch.CAPTURE_LIMIT - CONTENT.length + 1;
            f.service.preparations.capturedBytes.set(occupied);
            f.enqueue();
            waitFor(f.service, () -> f.service.preparing(f.target.id()).isEmpty());
            assertTrue(f.errors.toString(), f.errors.stream().anyMatch(value -> value.contains("1 GiB")));
            assertEquals(occupied, f.service.preparations.capturedBytes.get());
            assertEquals(0, f.service.directory("offers").list().length);
            f.service.preparations.capturedBytes.set(0);
            CountDownLatch release = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicInteger grants = new java.util.concurrent.atomic.AtomicInteger();
            f.service.preparations.captureWorker.submit(() -> { release.await(); return null; });
            try {
                assertTrue(f.service.sendKeyboardImage(f.target, f.uri, "image/png", grants::incrementAndGet));
                String id = f.service.preparing(f.target.id()).get(0).id;
                f.service.cancelPreparation(id);
                f.service.cancelPreparation(id);
                assertEquals(1, grants.get());
            } finally { release.countDown(); }
            waitFor(f.service, () -> f.service.preparations.preparing.isEmpty());
            assertEquals(0, f.service.preparations.capturedBytes.get());
            assertEquals(0, f.service.directory("offers").list().length);
            assertEquals(1, grants.get());
        }
    }

    @Test public void canceledWaitingBatchNeverResumes() throws Exception {
        try (Fixture f = new Fixture()) {
            f.enqueue();
            f.service.cancelPreparation(f.service.preparing(f.target.id()).get(0).id);
            f.switchNetwork();
            f.online();
            waitFor(f.service, () -> f.service.preparing(f.target.id()).isEmpty());
            assertNull(f.inbox.poll(250, TimeUnit.MILLISECONDS));
        }
    }

    @Test public void cancelingExhaustedHeadStartsNextBatchForSameContact() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            f.service.busy.set(true);
            f.enqueue();
            f.enqueue();
            SendPreparationQueue.Preparation first = f.service.preparing(f.target.id()).get(0);
            first.attempts = 4;
            f.service.busy.set(false);
            assertTrue(f.service.preparations.startNext());
            assertEquals("等待再次上线重试", first.state);
            waitFor(f.service, () -> f.inbox.size() == 1 && f.service.preparing(f.target.id()).size() == 1);
            f.service.cancelPreparation(first.id);
            waitFor(f.service, () -> f.inbox.size() == 1 && f.service.preparing(f.target.id()).isEmpty());
            assertEquals(1, f.inbox.size());
            assertTrue(f.errors.isEmpty());
        }
    }

    @Test public void offlineRefusalCommitsWithHistoryThenReplaysOnlyUnsavedFile() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            waitFor(f.service, () -> !f.remote.peers().isEmpty());
            LanNode.Peer recipient = f.remote.peers().get(0);
            LanNode.Peer sender = f.local.peers().get(0);
            File saved = new File(f.service.getFilesDir(), "saved.txt");
            File refused = new File(f.service.getFilesDir(), "refused.txt");
            Files.write(saved.toPath(), CONTENT);
            Files.write(refused.toPath(), CONTENT);
            LanNode.Message sent = f.remote.sendMessage(recipient, "部分拒收", Arrays.asList(saved, refused));
            waitFor(f.service, () -> f.service.waiting.size() == 2);
            f.service.node = null;
            File kept = f.service.receivedFile(sender, sent.number, sent.files.get(0));
            Files.createDirectories(kept.toPath().getParent());
            Files.write(kept.toPath(), CONTENT);
            File target = f.service.receivedFile(sender, sent.number, sent.files.get(1));
            File partial = LanNode.partialFile(sender, sent.number, sent.files.get(1), target);
            Files.write(partial.toPath(), new byte[]{1, 2});
            android.database.sqlite.SQLiteDatabase db = f.service.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_notice BEFORE INSERT ON pending_rejections "
                    + "BEGIN SELECT RAISE(ABORT,'通知写入失败'); END");
            f.service.reject(sender, sent.number);
            waitFor(f.service, () -> !f.service.receives.rejecting(sender.id(), sent.number, 1));
            assertTrue(partial.exists());
            assertEquals(2, f.service.waiting.size());
            assertEquals("已收到", f.service.store.findMessage(sender.id(), sent.number, false).state);
            assertTrue(f.remote.offering(recipient.id(), sent.number, 1));
            db.execSQL("DROP TRIGGER deny_notice");
            f.service.reject(sender, sent.number);
            waitFor(f.service, () -> !f.service.receives.rejecting(sender.id(), sent.number, 1));
            assertFalse(partial.exists());
            assertArrayEquals(CONTENT, Files.readAllBytes(kept.toPath()));
            assertTrue(f.remote.offering(recipient.id(), sent.number, 1));
            try (ChatStore reopened = new ChatStore(f.service)) {
                assertEquals(1, android.database.DatabaseUtils.queryNumEntries(
                        reopened.getReadableDatabase(), "pending_rejections"));
            }
            f.service.node = f.local;
            f.service.io.submit(f.service::publish).get();
            waitFor(f.service, () -> !f.remote.offering(recipient.id(), sent.number, 1)
                    && android.database.DatabaseUtils.queryNumEntries(db, "pending_rejections") == 0);
            assertTrue(f.remote.offering(recipient.id(), sent.number, 0));
        }
    }

    @Test public void reconnectDrainsNextRejectionPageAndForgettingRemovesOnlyMatchingDevice() throws Exception {
        try (Fixture f = new Fixture()) {
            android.database.sqlite.SQLiteDatabase db = f.service.store.getWritableDatabase();
            String insert = "INSERT INTO pending_rejections(device,fingerprint,packet,file,expires) VALUES(?,?,?,-1,?)";
            long expires = System.currentTimeMillis() + 60000;
            for (int i = 1; i <= 65; i++) {
                db.execSQL(insert, new Object[]{f.target.deviceId, f.target.fingerprint, i, expires});
            }
            db.execSQL(insert, new Object[]{f.target.deviceId, "b".repeat(64), 66, expires});
            f.online();
            f.service.io.submit(f.service::publish).get();
            waitFor(f.service, () -> android.database.DatabaseUtils.queryNumEntries(db, "pending_rejections") == 1);
            db.execSQL(insert, new Object[]{f.target.deviceId, f.target.fingerprint, 67, expires});
            f.service.forgetSecurity(f.target);
            f.service.io.submit(() -> {}).get();
            assertEquals(1, android.database.DatabaseUtils.queryNumEntries(db, "pending_rejections"));
            assertEquals(66, android.database.DatabaseUtils.longForQuery(db, "SELECT packet FROM pending_rejections", null));
        }
    }

    @Test public void longFolderPathsSplitWithoutLosingEntries() throws Exception {
        List<SendFiles.Entry> entries = new ArrayList<>();
        String prefix = ("深".repeat(72) + "/").repeat(24);
        for (int i = 0; i < 20; i++) entries.add(new SendFiles.Entry(Uri.EMPTY, prefix + i + ".txt"));
        for (int start = 0; start < entries.size();) {
            int end = SendFiles.batchEnd(entries, start);
            assertTrue(end > start && end - start < 20);
            List<Protocol.Attachment> files = new ArrayList<>();
            for (int i = start; i < end; i++) {
                Protocol.Attachment file = new Protocol.Attachment(i - start, i + ".txt", 1, 1);
                file.sha256 = "a".repeat(64);
                file.relativePath = entries.get(i).relative;
                files.add(file);
            }
            byte[] wire = Protocol.encode(1L << 52, "test", "host", Protocol.MESSAGE | Protocol.FILE | Protocol.UTF8,
                    "", Protocol.files(files), "1".repeat(32), null, "b".repeat(64), "2".repeat(32), 123);
            List<Protocol.Attachment> decoded = Protocol.parseFiles(Protocol.parse(wire).extra);
            assertEquals(files.size(), decoded.size());
            for (int i = start; i < end; i++) assertEquals(entries.get(i).relative, decoded.get(i - start).relativePath);
            start = end;
        }
        assertEquals(20, SendFiles.batchEnd(Collections.nCopies(21, new SendFiles.Entry(Uri.EMPTY, "目录/a")), 0));
    }

    @Test public void retryBudgetSurvivesLargeBatchUntilReconnect() {
        LinkedHashMap<String, ChatService.AutoRetryAttempt> attempts = new LinkedHashMap<>();
        for (int i = 0; i < ReceiveRetry.MAX_ATTEMPTS; i++) {
            assertTrue(AutoRetryCoordinator.markAutoRetry(attempts, "first", "1:1"));
            attempts.get("first").next = 0;
        }
        for (int i = 0; i < 5000; i++) AutoRetryCoordinator.markAutoRetry(attempts, "file/" + i, "1:1");
        assertFalse(AutoRetryCoordinator.markAutoRetry(attempts, "first", "1:1"));
        assertTrue(AutoRetryCoordinator.markAutoRetry(attempts, "first", "1:2"));
    }

    @Test public void messageNumbersReserveBeforeUseAndSkipOnRestart() throws Exception {
        File root = new File(RuntimeEnvironment.getApplication().getFilesDir(), "number-reservation");
        SecureIdentity identity = new SecureIdentity(root);
        File obstacle = new File(root, "message-sequence.new");
        assertTrue(obstacle.mkdir());
        assertThrows(IOException.class, identity::nextMessageNumber);
        assertTrue(obstacle.delete());
        long first = identity.nextMessageNumber();
        assertTrue(first >= (1L << 52));
        assertEquals(first + 4096, new SecureIdentity(root).nextMessageNumber());
        for (int i = 1; i < 4096; i++) assertEquals(first + i, identity.nextMessageNumber());
        assertEquals(first + 8192, identity.nextMessageNumber());
    }

    @Test public void queuedTextSurvivesSwitchPreservesReplyAndForwardsOnce() throws Exception {
        try (Fixture f = new Fixture()) {
            LanNode.Message reply = new LanNode.Message();
            reply.number = 71;
            reply.text = "引用 <original>";
            f.service.setReply(f.target.id(), reply);
            java.util.concurrent.atomic.AtomicInteger done = new java.util.concurrent.atomic.AtomicInteger();
            f.service.send(f.target, "第一条 😀", ok -> { if (ok) done.incrementAndGet(); });
            LanNode.Message forward = new LanNode.Message();
            forward.text = "转发二";
            f.service.forward(f.target, forward, f.target, ok -> { if (ok) done.incrementAndGet(); });
            waitFor(f.service, () -> done.get() == 2);
            List<LanNode.Message> rows;
            try (ChatStore reader = new ChatStore(f.service)) { rows = reader.history(f.target.id()); }
            assertEquals(2, rows.size());
            assertEquals(LanNode.Message.WAITING_TEXT, rows.get(0).state);
            assertEquals(0, f.local.pendingMessageCount());
            f.switchNetwork();
            f.online();
            waitFor(f.service, () -> f.inbox.size() == 2 && f.service.store.history(f.target.id()).stream()
                    .allMatch(message -> "已送达".equals(message.state)));
            assertEquals(rows.get(0).number, f.inbox.element().number);
            assertEquals(71, f.inbox.remove().replyPacket);
            assertEquals(rows.get(1).number, f.inbox.remove().number);
            assertEquals(2, f.service.store.history(f.target.id()).size());
        }
    }

    @Test public void textIsDeliveredWhileBothFileWorkersAreOccupied() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            CountDownLatch started = new CountDownLatch(2), release = new CountDownLatch(1);
            Runnable busy = () -> {
                started.countDown();
                try { assertTrue(release.await(15, TimeUnit.SECONDS)); }
                catch (InterruptedException error) { throw new AssertionError(error); }
            };
            Future<?> preparing = f.service.transferWorker.submit(busy);
            Future<?> retrying = f.service.retries.submit(busy);
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
                f.service.send(f.target, "文件处理期间发送文本", ignored -> {});
                waitFor(f.service, () -> !f.inbox.isEmpty());
                assertEquals("文件处理期间发送文本", f.inbox.remove().text);
            } finally { release.countDown(); }
            preparing.get();
            retrying.get();
        }
    }

    @Test public void queuedTextStopsOnCancelToggleAndRevocation() throws Exception {
        try (Fixture f = new Fixture()) {
            f.service.receiveSettingsChanged();
            for (String state : Arrays.asList("已取消发送", LanNode.Message.STOPPED_TEXT, "设备信任已撤销，已停止发送")) {
                f.service.send(f.target, state, ignored -> {});
                waitFor(f.service, () -> f.service.store.history(f.target.id()).stream().anyMatch(m -> state.equals(m.text)));
                LanNode.Message message = f.service.store.history(f.target.id()).stream()
                        .filter(m -> state.equals(m.text)).findFirst().get();
                if (state.equals("已取消发送")) f.service.cancelOutgoing(f.target.id(), message, ignored -> {});
                else if (state.equals(LanNode.Message.STOPPED_TEXT)) {
                    f.service.storage.settings().edit().putBoolean(ReceivedStorage.AUTO_RETRY, false).commit();
                    f.service.receiveSettingsChanged();
                } else f.service.forgetSecurity(f.target);
                waitFor(f.service, () -> state.equals(f.service.store.findMessage(f.target.id(), message.number, true).state));
                f.service.storage.settings().edit().putBoolean(ReceivedStorage.AUTO_RETRY, true).commit();
                f.service.receiveSettingsChanged();
            }
            f.local.security().ensureTrusted(f.target.deviceId, f.target.fingerprint, f.target.name);
            f.online();
            assertNull(f.inbox.poll(250, TimeUnit.MILLISECONDS));
        }
    }

    @Test public void stalePresenceCannotResetRetryBudgetAfterNetworkChanges() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            SendPreparationQueue.Preparation item =
                    new SendPreparationQueue.Preparation(f.service, f.target, "旧网络事件", 1);
            f.service.preparations.preparing.add(item);
            item.attempts = 4;
            item.lastOnline = false;
            LanNode.Peer live = f.local.peers().get(0);
            f.service.preparations.recovery.peersChanged(f.local, Collections.singletonMap(live.id(), live));
            Field epoch = LanNode.class.getDeclaredField("transportEpoch");
            epoch.setAccessible(true);
            epoch.setInt(f.local, epoch.getInt(f.local) + 1);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("旧网在线回调不能改写新网络重试状态", 4, item.attempts);
            assertFalse(item.lastOnline);
        }
    }

    @Test public void switchingWhileVerifyingResumesWithoutTrustErrorOrDuplicate() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            Field connector = LanNode.class.getDeclaredField("peerConnector");
            connector.setAccessible(true);
            Object original = connector.get(f.local);
            CountDownLatch entered = new CountDownLatch(1);
            connector.set(f.local, Proxy.newProxyInstance(LanNode.class.getClassLoader(),
                    new Class<?>[] {connector.getType()}, (proxy, method, args) -> {
                        Socket socket = (Socket) args[0];
                        entered.countDown();
                        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                        while (!socket.isClosed() && System.nanoTime() < end) Thread.sleep(10);
                        if (!socket.isClosed()) throw new AssertionError("切网未关闭旧拨号");
                        throw new IOException("网络连接已中断");
                    }));
            try {
                f.enqueue();
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                f.switchNetwork();
            } finally {
                connector.set(f.local, original);
            }
            f.local.probe(LanNode.endpoint("127.0.0.1:" + f.remote.port()));
            waitFor(f.service, () -> f.inbox.size() == 1 && f.service.preparing(f.target.id()).isEmpty());
            assertEquals(1, f.service.store.history(f.target.id()).size());
            assertTrue("切网被误报为失败：" + f.errors, f.errors.isEmpty());
        }
    }

    @Test public void disabledRetryAndRevokedTrustDoNotResume() throws Exception {
        for (boolean revoke : new boolean[] {false, true}) try (Fixture f = new Fixture()) {
            f.enqueue();
            if (revoke) f.local.forgetSecurity(f.target);
            else f.service.getSharedPreferences("settings", 0).edit()
                    .putBoolean(ReceivedStorage.AUTO_RETRY, false).commit();
            f.service.receiveSettingsChanged();
            waitFor(f.service, () -> f.service.preparing(f.target.id()).isEmpty());
            f.online();
            assertNull(f.inbox.poll(250, TimeUnit.MILLISECONDS));
        }
    }

    @Test public void togglingRetryOffAndOnRestoresNewWorkAndKeepsManualSending() throws Exception {
        try (Fixture f = new Fixture()) {
            f.enqueue();
            assertEquals("等待上线自动发送", f.service.preparing(f.target.id()).get(0).state);
            f.service.getSharedPreferences("settings", 0).edit()
                    .putBoolean(ReceivedStorage.AUTO_RETRY, false).commit();
            f.service.receiveSettingsChanged();
            waitFor(f.service, () -> f.service.preparing(f.target.id()).isEmpty());
            assertTrue(f.inbox.isEmpty());
            f.service.getSharedPreferences("settings", 0).edit()
                    .putBoolean(ReceivedStorage.AUTO_RETRY, true).commit();
            f.service.receiveSettingsChanged();
            assertTrue("关闭时已退出的批次不能重新复活", f.service.preparing(f.target.id()).isEmpty());
            f.enqueue();
            assertEquals(1, f.service.preparing(f.target.id()).size());
            f.online();
            waitFor(f.service, () -> f.inbox.size() == 1 && f.service.preparing(f.target.id()).isEmpty());
            f.service.getSharedPreferences("settings", 0).edit()
                    .putBoolean(ReceivedStorage.AUTO_RETRY, false).commit();
            f.service.receiveSettingsChanged();
            LanNode.Peer live = f.local.peers().stream().filter(peer -> peer.online).findFirst().orElseThrow();
            f.service.sendFiles(live, Collections.singletonList(f.uri));
            waitFor(f.service, () -> f.inbox.size() == 2 && f.service.preparing(live.id()).isEmpty());
            assertEquals("关闭自动重试不应影响正常手动发送", 2, f.inbox.size());
        }
    }

    @Test public void newerTransferDoesNotDiscardDeferredBatchBeforeMainCallback() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            SendPreparationQueue.Preparation item =
                    new SendPreparationQueue.Preparation(f.service, f.target, "待恢复批次", 1);
            f.service.preparations.preparing.add(item);
            CountDownLatch failed = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicInteger runs = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicInteger cleanups = new java.util.concurrent.atomic.AtomicInteger();
            f.service.transferJob(task -> {
                if (runs.incrementAndGet() == 1) {
                    failed.countDown();
                    throw new LanNode.TransportUnavailableException("模拟旧任务网络中断");
                }
            }, () -> {
                cleanups.incrementAndGet();
                f.service.preparations.preparing.remove(item);
            }, "完成", "取消", true, item);
            assertTrue(failed.await(3, TimeUnit.SECONDS));
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (f.service.busy.get() && System.nanoTime() < end) Thread.sleep(10);
            assertFalse(f.service.busy.get());
            // 模拟主线程处理旧完成回调前，用户已启动另一任务而改变了代次。
            f.service.transferEpoch.incrementAndGet();
            waitFor(f.service, () -> runs.get() == 2 && cleanups.get() == 1);
            assertTrue(f.service.preparing(f.target.id()).isEmpty());
        }
    }

    @Test public void changedIdentityOnOriginalPeerCannotRetargetWaitingBatch() throws Exception {
        try (Fixture f = new Fixture()) {
            f.enqueue();
            SendPreparationQueue.Preparation saved = f.service.preparing(f.target.id()).get(0);
            String expected = saved.target.fingerprint;
            f.target.deviceId = "f".repeat(32);
            f.target.fingerprint = "e".repeat(64);
            f.target.endpoint = LanNode.endpoint("127.0.0.1:" + TestPorts.chat());
            assertEquals(expected, saved.target.fingerprint);
            f.switchNetwork();
            f.online();
            waitFor(f.service, () -> !f.inbox.isEmpty());
            assertEquals(1, f.inbox.size());
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "w320dp-h640dp-xhdpi")
    public void waitingCardRendersAndCancelsInBothThemes() throws Exception {
        for (boolean dark : new boolean[] {false, true}) try (Fixture f = new Fixture()) {
            f.service.getSharedPreferences("settings", 0).edit()
                    .putBoolean("auto_connect", false).putBoolean("connection_enabled", false)
                    .putBoolean("follow_system_theme", false).putBoolean("dark_mode", dark).commit();
            f.service.store.peer(f.target);
            Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
                    new ComponentName(f.service, ChatService.class), f.service.onBind(new Intent()));
            try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
                MainActivity activity = controller.get();
                activity.open(f.target.id());
                f.service.send(f.target, "离线文本 😀", ok -> assertTrue(ok));
                f.enqueue();
                waitFor(f.service, () -> activity.messages.findViewWithTag("preparation-cancel") != null);
                for (int turn = 0; turn < 3; turn++) {
                    View previous = activity.messages.findViewWithTag("preparation-cancel");
                    activity.open("");
                    assertTrue(activity.preparationRows.isEmpty());
                    activity.open(f.target.id());
                    waitFor(f.service, () -> activity.messages.findViewWithTag("preparation-cancel") != null);
                    assertNotSame(previous, activity.messages.findViewWithTag("preparation-cancel"));
                    activity.rerenderPreservingState();
                    waitFor(f.service, () -> activity.messages.findViewWithTag("preparation-cancel") != null);
                }
                for (int i = 0; i < 8; i++) {
                    f.service.io.submit(() -> {}).get(3, TimeUnit.SECONDS);
                    f.service.archive.submit(() -> {}).get(3, TimeUnit.SECONDS);
                    Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
                }
                View decor = activity.getWindow().getDecorView();
                decor.measure(View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(1280, View.MeasureSpec.EXACTLY));
                decor.layout(0, 0, 640, 1280);
                TextView status = decor.findViewWithTag("preparation-status");
                assertNotNull(status);
                assertEquals("等待上线自动发送", status.getText().toString());
                assertEquals(0, status.getLayout().getEllipsisCount(0));
                Bitmap bitmap = Bitmap.createBitmap(640, 1280, Bitmap.Config.ARGB_8888);
                decor.draw(new Canvas(bitmap));
                File preview = new File(System.getProperty("feiq.previewDir"), "android-waiting-" + dark + ".png");
                try (FileOutputStream output = new FileOutputStream(preview)) {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output));
                } finally {
                    bitmap.recycle();
                }
                assertTrue(decor.findViewWithTag("preparation-cancel").performClick());
                waitFor(f.service, () -> f.service.preparing(f.target.id()).isEmpty());
                assertTrue(f.inbox.isEmpty());
            }
        }
    }

    @Test public void s1LegacySqliteMigrationAndTextMutationNeverReviveTerminals() throws Exception {
        try (Fixture f = new Fixture()) {
            String peerId = f.target.id();
            f.service.store.peer(f.target);
            long t = System.currentTimeMillis() - 60_000L;
            String sha = "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee";

            LanNode.Message mManual4 = new LanNode.Message();
            mManual4.number = 101; mManual4.outgoing = true; mManual4.time = t; mManual4.text = "手动4";
            SendRetry.MANUAL.set(mManual4, "自定义手动提示");
            f.service.store.message(f.target, mManual4, false, true);

            LanNode.Message mLegacy0 = new LanNode.Message();
            mLegacy0.number = 102; mLegacy0.outgoing = true; mLegacy0.time = t + 1; mLegacy0.text = "旧0手动";
            mLegacy0.state = LanNode.Message.STOPPED_TEXT;
            f.service.store.message(f.target, mLegacy0, false, true);

            LanNode.Message mDelivered = new LanNode.Message();
            mDelivered.number = 103; mDelivered.outgoing = true; mDelivered.time = t + 2; mDelivered.text = "已送达";
            SendRetry.STOPPED.set(mDelivered, "已送达");
            f.service.store.message(f.target, mDelivered, false, true);

            LanNode.Message mCanceled = new LanNode.Message();
            mCanceled.number = 104; mCanceled.outgoing = true; mCanceled.time = t + 3; mCanceled.text = "已取消";
            SendRetry.STOPPED.set(mCanceled, "已取消发送");
            f.service.store.message(f.target, mCanceled, false, true);

            LanNode.Message mRetryable = new LanNode.Message();
            mRetryable.number = 105; mRetryable.outgoing = true; mRetryable.time = t + 4; mRetryable.text = "可重试发件";
            mRetryable.textRecipient = peerId;
            SendRetry.RETRYABLE.set(mRetryable, "发送失败");
            f.service.store.message(f.target, mRetryable, false, true);

            LanNode.Message mIncoming = new LanNode.Message();
            mIncoming.number = 201; mIncoming.outgoing = false; mIncoming.time = t + 5; mIncoming.text = "[文件] 混合"; mIncoming.state = "已收到";
            String[] names = {"saved.bin", "refused.bin", "paused.bin", "canceled.bin", "retryable.bin"};
            for (int i = 0; i < names.length; i++) {
                Protocol.Attachment a = new Protocol.Attachment(i, names[i], 32, 1);
                a.sha256 = sha;
                mIncoming.files.add(a);
            }
            f.service.store.message(f.target, mIncoming, false, true);
            String[] states = {"已保存", "已拒绝", "已暂停", "对方已取消发送", "接收失败 · 点击续传"};
            ReceiveRetry[] policies = {ReceiveRetry.STOPPED, ReceiveRetry.STOPPED, ReceiveRetry.STOPPED, ReceiveRetry.STOPPED, ReceiveRetry.INTERRUPTED};
            for (int i = 0; i < 5; i++) {
                f.service.store.transfer(ChatService.fileKey(peerId, 201, i, false), peerId, 201,
                        i == 0 ? 100 : 0, states[i], false, policies[i]);
            }

            // 模拟旧库 0 编码 + 改写显示文案，核对绝不复活已送达/已取消/已保存/已拒绝/已暂停
            android.database.sqlite.SQLiteDatabase db = f.service.store.getWritableDatabase();
            db.execSQL("UPDATE messages SET send_retry=0 WHERE peer=? AND packet=102", new Object[]{peerId});
            db.execSQL("UPDATE messages SET state='连接失败_改文案' WHERE peer=? AND packet IN (103,104)", new Object[]{peerId});
            db.execSQL("UPDATE transfer_states SET state='接收失败_改文案' WHERE peer=? AND packet=201 AND task NOT LIKE '%/4/false'", new Object[]{peerId});

            List<LanNode.Message> all = f.service.store.allMessagesForPeer(peerId);
            assertEquals("改文案后全部旧记录仍可读", 6, all.size());
            LanNode.Message r101 = f.service.store.findMessage(peerId, 101, true);
            LanNode.Message r102 = f.service.store.findMessage(peerId, 102, true);
            LanNode.Message r103 = f.service.store.findMessage(peerId, 103, true);
            LanNode.Message r104 = f.service.store.findMessage(peerId, 104, true);
            assertTrue(r101.canRetry() && SendRetry.of(r101) == SendRetry.MANUAL);
            assertTrue(r102.canRetry() && SendRetry.of(r102) == SendRetry.MANUAL);
            assertFalse(r103.canRetry());
            assertFalse(r104.canRetry());

            List<ChatStore.OutgoingCandidate> outPage = f.service.store.unconfirmedOutgoingPage(peerId, null, 64, true);
            assertEquals("仅允许重试的原号任务应进入发件重试页", 1, outPage.size());
            assertEquals(105L, outPage.get(0).message.number);

            List<ChatStore.FileTask> recvPage = new FileTaskIndex(f.service.store).retryPage(peerId, true, null, 64);
            assertEquals("入站终态和暂停改文案后不得进入重试页", 1, recvPage.size());
            assertEquals(4, recvPage.get(0).file.id);
        }
    }

    @Test public void r1EditorDraftPreservedOnCommitFailureAndRestartRecoversOriginalPacket() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            LanNode.Peer live = f.local.peers().get(0);
            LanNode.Message anchor = new LanNode.Message();
            anchor.number = 701; anchor.outgoing = false; anchor.time = System.currentTimeMillis() - 1000;
            anchor.text = "被引用原消息"; anchor.state = "已收到";
            f.service.store.message(live, anchor, false, true);

            DraftStore drafts = new DraftStore(f.service);
            drafts.save(live.id(), "R1安卓草稿文字");
            f.service.setReply(live.id(), anchor);

            android.database.sqlite.SQLiteDatabase db = f.service.store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER deny_r1_draft BEFORE INSERT ON messages WHEN NEW.outgoing=1 "
                    + "BEGIN SELECT RAISE(ABORT,'R1模拟写库失败'); END");
            CountDownLatch failDone = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean failOk = new java.util.concurrent.atomic.AtomicBoolean(true);
            f.service.send(live, "R1安卓草稿文字", true, ok -> { failOk.set(ok); failDone.countDown(); });
            waitFor(f.service, () -> failDone.getCount() == 0);
            assertFalse("写失败回调应返回 false", failOk.get());
            assertTrue("写失败不得投递到对端", f.inbox.isEmpty());
            assertEquals("写失败必须保留草稿", "R1安卓草稿文字", drafts.read(live.id()));
            assertNotNull("写失败必须保留引用目标", f.service.replyTarget(live.id()));
            assertEquals(701L, f.service.replyTarget(live.id()).number);

            db.execSQL("DROP TRIGGER deny_r1_draft");
            CountDownLatch okDone = new CountDownLatch(1);
            java.util.concurrent.atomic.AtomicBoolean sendOk = new java.util.concurrent.atomic.AtomicBoolean(false);
            f.service.send(live, "R1安卓草稿文字", true, ok -> { sendOk.set(ok); okDone.countDown(); });
            waitFor(f.service, () -> okDone.getCount() == 0 && f.inbox.size() == 1);
            assertTrue(sendOk.get());
            assertEquals("", drafts.read(live.id()));
            assertNull(f.service.replyTarget(live.id()));
            LanNode.Message received = f.inbox.remove();
            assertEquals("R1安卓草稿文字", received.text);
            assertEquals(701L, received.replyPacket);
            assertEquals(1, f.service.store.allMessagesForPeer(live.id()).stream().filter(m -> m.outgoing).count());

            // 模拟提交后异常退出 -> 重开存储 recoverPending 按原号恢复送达，双方各只有一条
            LanNode.Message crashMsg = new LanNode.Message();
            crashMsg.number = 88099; crashMsg.outgoing = true; crashMsg.time = System.currentTimeMillis();
            crashMsg.text = "R1重启原号恢复"; crashMsg.textRecipient = live.deviceId + "/" + live.fingerprint;
            SendRetry.AWAITING_ACK.set(crashMsg, "等待确认");
            f.service.store.message(live, crashMsg, false, true);
            try (ChatStore reopened = new ChatStore(f.service)) {
                reopened.recoverPending();
                LanNode.Message hydrated = reopened.findMessage(live.id(), 88099, true);
                assertNotNull(hydrated);
                assertEquals("上次退出，未确认送达", hydrated.state);
                assertEquals(SendRetry.RETRYABLE, SendRetry.of(hydrated));
            }
            f.service.scheduleAutoRetry();
            waitFor(f.service, () -> !f.inbox.isEmpty()
                    && "已送达".equals(f.service.store.findMessage(live.id(), 88099, true).state));
            LanNode.Message recovered = f.inbox.remove();
            assertEquals(88099L, recovered.number);
            assertEquals("R1重启原号恢复", recovered.text);
            assertEquals(1, f.service.store.allMessagesForPeer(live.id()).stream()
                    .filter(m -> m.outgoing && m.number == 88099).count());
        }
    }

    @Test public void r3RealLoopbackTlsInterruptAfter40ItemsResumesRemaining60Once() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            f.service.getSharedPreferences("settings", 0).edit().putBoolean(ReceivedStorage.AUTO_RETRY, false).commit();
            int beforeEpoch = f.local.transportEpoch();
            java.util.concurrent.atomic.AtomicInteger committed = new java.util.concurrent.atomic.AtomicInteger();
            Field listenerField = LanNode.class.getDeclaredField("listener");
            listenerField.setAccessible(true);
            LanNode.Listener baseListener = (LanNode.Listener) listenerField.get(f.local);
            listenerField.set(f.local, new LanNode.Listener() {
                public void peersChanged() { baseListener.peersChanged(); }
                public void networkReset() { baseListener.networkReset(); }
                public boolean commitOutgoing(LanNode.Peer peer, LanNode.Message message) throws IOException {
                    if (committed.incrementAndGet() == 3) {
                        try {
                            long waitEnd = System.currentTimeMillis() + 5000;
                            while (f.inbox.size() < 2 && System.currentTimeMillis() < waitEnd) Thread.sleep(10);
                            Object discovery = field(f.local, "discovery");
                            Method sw = discovery.getClass().getDeclaredMethod("switchNetwork", Object.class);
                            sw.setAccessible(true);
                            sw.invoke(discovery, "loopback-tls-interrupt-" + (++f.network));
                        } catch (Exception e) {
                            throw new IOException("切网失败", e);
                        }
                        throw new LanNode.TransportUnavailableException("回环网络代次切换，旧TLS已关闭");
                    }
                    return baseListener.commitOutgoing(peer, message);
                }
                public void error(String value) { baseListener.error(value); }
                public void message(LanNode.Peer peer, LanNode.Message message, boolean update) {
                    baseListener.message(peer, message, update);
                }
            });

            List<Uri> uris = new ArrayList<>();
            for (int i = 0; i < 50; i++) uris.add(Uri.withAppendedPath(f.uri, "中文_" + i + ".txt"));
            for (int i = 0; i < 50; i++) uris.add(Uri.withAppendedPath(f.uri, "english_" + i + ".txt"));
            f.service.sendFiles(f.local.peers().get(0), uris);
            waitFor(f.service, () -> f.service.preparations.preparing.stream().anyMatch(item -> item.awaitingContinue)
                    && f.service.queuedTransfers() == 1);
            assertTrue("应真实切换网络代次", f.local.transportEpoch() > beforeEpoch);
            SendPreparationQueue.Preparation item = f.service.preparations.preparing.get(0);
            assertEquals(40, item.submitted);
            assertEquals(2, f.inbox.size());

            f.local.refresh();
            f.local.probe(LanNode.endpoint("127.0.0.1:" + f.remote.port()));
            waitFor(f.service, () -> f.local.networkAvailable()
                    && f.local.peers().stream().anyMatch(p -> p.online && "2".repeat(32).equals(p.deviceId)));
            f.service.preparations.continueRemaining(item);
            f.service.preparations.continueRemaining(item);
            waitFor(f.service, () -> f.inbox.size() == 5 && f.service.preparations.preparing.isEmpty());
            assertEquals(100, f.inbox.stream().mapToInt(row -> row.files.size()).sum());
            assertEquals(5, f.inbox.stream().map(row -> row.number).distinct().count());
            assertEquals(100, item.submitted);
        }
    }

    @Test public void r4LargeBatchTenFilesDeleteTwoDeleteAllRedownloadAndMixedSummary() throws Exception {
        try (Fixture f = new Fixture()) {
            f.online();
            List<File> srcFiles = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                File file = new File(f.service.getCacheDir(), "r4-item-" + i + ".bin");
                Files.write(file.toPath(), ("R4-ANDROID-" + i + "-DATA").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                srcFiles.add(file);
            }
            LanNode.Peer localPeerOnRemote = f.remote.peers().get(0);
            LanNode.Message sent = f.remote.sendMessage(localPeerOnRemote, "R4十项批次", srcFiles);
            waitFor(f.service, () -> f.service.store.findMessage(f.target.id(), sent.number, false) != null);
            LanNode.Message receivedMsg = f.service.store.findMessage(f.target.id(), sent.number, false);
            assertEquals(10, receivedMsg.files.size());

            LanNode.Peer senderOnLocal = f.local.peers().get(0);
            for (int i = 0; i < 10; i++) {
                Protocol.Attachment att = receivedMsg.files.get(i);
                File dest = f.service.receivedFile(f.target.id(), sent.number, att);
                dest.getParentFile().mkdirs();
                f.local.receiveFile(senderOnLocal, sent.number, att, dest, new LanNode.Transfer(), null);
                f.service.store.transfer(ChatService.fileKey(f.target.id(), sent.number, att.id, false),
                        f.target.id(), sent.number, 100, "已保存", false, ReceiveRetry.STOPPED);
                f.service.rememberReceivedBefore(ChatService.fileKey(f.target.id(), sent.number, att.id, false), false);
            }
            assertEquals("已保存", IncomingBatchState.formatBatchSummary(10, 10, 0, 0, 0));

            // 删 2 项 -> 历史完成数维持 10，本机保留数 = 8
            for (int i = 0; i < 2; i++) {
                Protocol.Attachment att = receivedMsg.files.get(i);
                File dest = f.service.receivedFile(f.target.id(), sent.number, att);
                String key = ChatService.fileKey(f.target.id(), sent.number, att.id, false);
                assertTrue(f.service.receivedFiles.commitDeletion(key, f.target.id(), sent.number, dest, true, f.service.receiveEpoch(), null, null));
                assertFalse(dest.exists());
            }
            assertEquals("已接收 10 / 10 · 本机已删除 2", IncomingBatchState.formatBatchSummary(10, 8, 2, 0, 0));

            // 再删余下 8 项 -> 历史完成数维持 10，本机保留数 = 0
            for (int i = 2; i < 10; i++) {
                Protocol.Attachment att = receivedMsg.files.get(i);
                File dest = f.service.receivedFile(f.target.id(), sent.number, att);
                String key = ChatService.fileKey(f.target.id(), sent.number, att.id, false);
                assertTrue(f.service.receivedFiles.commitDeletion(key, f.target.id(), sent.number, dest, true, f.service.receiveEpoch(), null, null));
            }
            assertEquals("已接收 10 / 10 · 本机已删除 10", IncomingBatchState.formatBatchSummary(10, 0, 10, 0, 0));

            // 重收第 0 项 -> 文件字节完整，历史完成数不倒退，保留数恢复 1
            Protocol.Attachment first = receivedMsg.files.get(0);
            File redl = f.service.receivedFile(f.target.id(), sent.number, first);
            f.local.receiveFile(senderOnLocal, sent.number, first, redl, new LanNode.Transfer(), null);
            assertArrayEquals(Files.readAllBytes(srcFiles.get(0).toPath()), Files.readAllBytes(redl.toPath()));
            assertEquals("已接收 10 / 10 · 本机已删除 9", IncomingBatchState.formatBatchSummary(10, 1, 9, 0, 0));

            // 混合批次（已保存 + 已删除 + 已拒绝 + 对方已取消 + 待接收 -> 终结）
            assertEquals("已接收 2 / 5 · 本机已删除 1 · 已拒绝 1 · 对方已取消发送 1",
                    IncomingBatchState.formatBatchSummary(5, 1, 1, 1, 1));
            assertEquals("已接收 2 / 5 · 本机已删除 1 · 已拒绝 2 · 对方已取消发送 1",
                    IncomingBatchState.formatBatchSummary(5, 1, 1, 2, 1));
        }
    }
}
