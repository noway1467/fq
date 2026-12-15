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

    private static void waitFor(ChatService service, BooleanSupplier done) throws Exception {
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

    private static final class Fixture implements AutoCloseable {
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
}
