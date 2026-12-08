package org.feiqlight.android;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.provider.DocumentsContract;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLException;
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
@Config(sdk = 35)
public final class Review128Test {
    private Context app() { return RuntimeEnvironment.getApplication(); }
    private Uri document(int number) { return Uri.parse("content://review128/document/" + number); }
    private boolean held(Uri uri) {
        return app().getContentResolver().getPersistedUriPermissions().stream()
                .anyMatch(permission -> permission.isReadPermission() && permission.getUri().equals(uri));
    }

    @Test public void sendingStopsRequestingNewGrantsAtNinetySix() throws Exception {
        DocumentGrants grants = DocumentGrants.get(app());
        for (int index = 0; index < 100; index++) grants.tryTakeForSend(document(index));
        assertEquals(96, app().getContentResolver().getPersistedUriPermissions().size());
        assertTrue(held(document(95)));
        assertFalse(held(document(96)));
        grants.tryTakeForSend(document(0));
        assertTrue(held(document(0)));
    }

    @Test public void guestSelectionAndSessionReleaseOnlyTheirNewGrants() throws Exception {
        Uri permanent = document(1), temporary = document(2);
        app().getContentResolver().takePersistableUriPermission(permanent, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        DocumentGrants grants = DocumentGrants.get(app());
        DocumentGrants.Lease selection = grants.borrow(Arrays.asList(permanent, temporary));
        DocumentGrants.Lease session = grants.borrow(Collections.singleton(temporary));
        selection.close();
        assertTrue(held(temporary));
        session.close();
        session.close();
        assertFalse(held(temporary));
        assertTrue(held(permanent));
    }

    @Test public void quotaFailureRollsBackOnlyTheNewPartialSelection() throws Exception {
        DocumentGrants grants = DocumentGrants.get(app());
        for (int index = 0; index < 95; index++) grants.tryTakeForSend(document(index));
        IOException error = assertThrows(IOException.class,
                () -> grants.borrow(Arrays.asList(document(95), document(96))));
        assertTrue(error.getMessage().contains("96"));
        assertEquals(95, app().getContentResolver().getPersistedUriPermissions().size());
        assertFalse(held(document(95)));
        assertTrue(app().getSharedPreferences("guest_uri_grants", 0)
                .getStringSet("owned", Collections.emptySet()).isEmpty());
    }

    @Test public void otherFeaturesCanKeepGuestGrantWhileSessionIsOpen() throws Exception {
        DocumentGrants grants = DocumentGrants.get(app());
        Uri tree = DocumentsContract.buildTreeDocumentUri("review128", "tree");
        Uri child = DocumentsContract.buildDocumentUriUsingTree(tree, "child");
        DocumentGrants.Lease lease = grants.borrow(Collections.singleton(tree));
        grants.retain(Collections.singleton(child));
        lease.close();
        assertTrue("聊天使用父树授权后不能被访客清理", held(tree));
        Uri receive = document(2);
        lease = grants.borrow(Collections.singleton(receive));
        grants.takePermanent(receive, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        lease.close();
        assertTrue(held(receive));
        assertTrue(app().getContentResolver().getPersistedUriPermissions().stream()
                .anyMatch(permission -> permission.getUri().equals(receive) && permission.isWritePermission()));
    }

    @Test public void stoppedProcessGuestLedgerIsRecoveredWithoutReleasingPermanentGrants() {
        Uri guest = document(1), permanent = document(2);
        app().getContentResolver().takePersistableUriPermission(guest, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        app().getContentResolver().takePersistableUriPermission(permanent, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        app().getSharedPreferences("guest_uri_grants", 0).edit()
                .putStringSet("owned", Collections.singleton(guest.toString())).commit();
        DocumentGrants.get(app());
        assertFalse(held(guest));
        assertTrue(held(permanent));
    }

    @Test public void updateCacheRejectsMissingAndForeignDownloadPages() {
        SharedPreferences prefs = app().getSharedPreferences("review128-update", 0);
        UpdateChecks checks = new UpdateChecks(prefs, () -> null, System::currentTimeMillis);
        for (String page : new String[]{"", "https://example.com/download",
                "https://github.com/noway1467/fq.evil/releases/tag/v99.0.0"}) {
            prefs.edit().putString("version", "99.0.0").putString("page", page).commit();
            assertNull(checks.unseen());
        }
        prefs.edit().putString("page", UpdateChecker.REPOSITORY + "/releases/tag/v99.0.0").commit();
        assertNotNull(checks.unseen());
    }

    @Test public void updateFailuresKeepChineseReasonsWithoutRawNetworkExceptions() {
        for (Exception failure : new Exception[]{new ConnectException("Connection refused"),
                new SSLException("Handshake failed"), new SocketException("Socket closed"),
                new IOException("unexpected end of stream")}) {
            assertEquals("无法检查更新，请检查网络后重试", UpdateChecker.errorMessage(failure));
        }
        assertEquals("检查更新超时，请稍后重试", UpdateChecker.errorMessage(new SocketTimeoutException()));
        assertEquals("检查更新过于频繁，请稍后重试",
                UpdateChecker.errorMessage(new UpdateChecker.CheckFailure("检查更新过于频繁，请稍后重试")));
    }

    @Test public void canceledProviderOperationDoesNotPublishAnError() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        List<String> errors = new CopyOnWriteArrayList<>();
        service.observe(new ChatService.Observer() {
            public void changed() { }
            public void error(String message) { errors.add(message); }
        });
        AtomicBoolean cleaned = new AtomicBoolean();
        try {
            assertTrue(service.transferJob(task -> {
                task.close();
                throw new OperationCanceledException("The operation has been canceled.");
            }, () -> cleaned.set(true), "已完成", "已取消"));
            service.transferWorker.submit(() -> { }).get(5, TimeUnit.SECONDS);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue(cleaned.get());
            assertFalse(service.busy());
            assertTrue(errors.toString(), errors.isEmpty());
            assertEquals("已取消", service.transferOutcome);
        } finally {
            controller.destroy();
        }
    }

    @Test public void stopReleasesGuestGrantsEvenBeforePreparationWorkerStarts() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        org.feiqlight.android.core.LanNode.Listener listener = new org.feiqlight.android.core.LanNode.Listener() {
            public void peersChanged() { }
            public void error(String value) { }
            public void message(org.feiqlight.android.core.LanNode.Peer peer,
                    org.feiqlight.android.core.LanNode.Message message, boolean update) { }
        };
        try (org.feiqlight.android.core.LanNode node = new org.feiqlight.android.core.LanNode(
                TestPorts.chat(), true, "review128", "host", "测试", "", listener)) {
            node.start();
            service.node = node;
            service.guestTasks.execute(() -> {
                entered.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Uri source = document(128);
            service.guestHost.selectGuestFiles(Collections.singletonList(source));
            service.startGuest(Collections.singletonList(source), false, ignored -> { });
            List<Boolean> secondAttempt = new ArrayList<>();
            service.startGuest(Collections.singletonList(source), false, secondAttempt::add);
            assertEquals("准备期间重复启动应被拒绝且不取消原任务", Collections.singletonList(false), secondAttempt);
            assertTrue(held(source));
            service.stopGuest();
            assertFalse("尚未执行的准备任务泄漏授权", held(source));
            assertTrue(service.guestHost.guestFiles().isEmpty());
        } finally {
            release.countDown();
            controller.destroy();
        }
    }

    @Test public void reconnectFailurePreservesMemoryAndPersistedPercentage() throws Exception {
        ServiceController<ChatService> controller = Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        try {
            service.io.submit(() -> { }).get(5, TimeUnit.SECONDS);
            for (boolean cached : new boolean[]{false, true}) {
                org.feiqlight.android.core.LanNode.Peer peer = new org.feiqlight.android.core.LanNode.Peer(
                        org.feiqlight.android.core.LanNode.endpoint("127.0.0.1:24250"),
                        "review-resume", "host", "断点验收", "");
                org.feiqlight.android.core.LanNode.Message message = new org.feiqlight.android.core.LanNode.Message();
                message.number = cached ? 129 : 128;
                message.text = "合成断点";
                message.time = System.currentTimeMillis();
                message.state = "已收到";
                org.feiqlight.android.core.Protocol.Attachment file =
                        new org.feiqlight.android.core.Protocol.Attachment(0, "resume.bin", 100, 1);
                message.files = Collections.singletonList(file);
                String key = ChatService.fileKey(peer.id(), message.number, 0, false);
                service.io.submit(() -> {
                    service.store.message(peer, message, false, false);
                    service.store.transfer(key, peer.id(), message.number, 80, "已暂停");
                }).get(5, TimeUnit.SECONDS);
                if (cached) service.fileProgress.put(key, new ChatService.FileProgress(80, "已暂停", null));
                service.receive(peer, message.number, file);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (service.busy() && System.nanoTime() < deadline) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle();
                    Thread.sleep(10);
                }
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                assertFalse(service.busy());
                assertEquals(80, service.progress(peer.id(), message.number, 0, false).percent);
                service.io.submit(() -> { }).get(5, TimeUnit.SECONDS);
                assertEquals(80, service.store.transfer(key).percent);
            }
        } finally {
            controller.destroy();
        }
    }

    @Test public void missingDocumentDisplayNameUsesSafeFallback() throws Exception {
        FileFeaturesTest.Docs docs = FileFeaturesTest.provider(app());
        docs.stableMetadata = true;
        String id = docs.createDocument("root", "text/plain", "test.txt");
        Uri uri = DocumentsContract.buildDocumentUri("feiq.documents", id);
        app().getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        for (String name : new String[]{null, ""}) {
            docs.names.put(id, name);
            assertEquals("文件", new DocumentSource(app(), uri).name());
        }
    }
}
