package org.feiqlight.android;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.provider.DocumentsContract;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.feiqlight.android.core.LanNode;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowContentResolver;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public class DocumentCancellationTest {
    @Test public void cancelWhileProviderOpensCopyStreamStopsBeforeCopyStarts() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CountDownLatch entered = new CountDownLatch(1), released = new CountDownLatch(1);
        ContentProvider provider = new ContentProvider() {
            public boolean onCreate() { return true; }
            @Override public android.content.res.AssetFileDescriptor openAssetFile(
                    Uri uri, String mode, CancellationSignal signal) {
                assertNotNull(signal);
                signal.setOnCancelListener(released::countDown);
                entered.countDown();
                try { assertTrue(released.await(3, TimeUnit.SECONDS)); }
                catch (InterruptedException error) { throw new AssertionError(error); }
                signal.throwIfCanceled();
                throw new AssertionError("已取消的来源仍返回流");
            }
            @Override public android.content.res.AssetFileDescriptor openTypedAssetFile(
                    Uri uri, String mimeType, Bundle options, CancellationSignal signal) {
                return openAssetFile(uri, "r", signal);
            }
            public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) { return null; }
            public String getType(Uri uri) { return "application/octet-stream"; }
            public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
            public int update(Uri uri, ContentValues values, String where, String[] args) { return 0; }
            public int delete(Uri uri, String where, String[] args) { return 0; }
        };
        ProviderInfo info = new ProviderInfo();
        info.authority = "feiq.slow.open";
        info.exported = info.grantUriPermissions = true;
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal(info.authority, provider);
        LanNode.Transfer task = new LanNode.Transfer();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> pending = worker.submit(() -> {
                try (SendContentAccess content = new SendContentAccess(context, task)) {
                    assertThrows(android.os.OperationCanceledException.class,
                            () -> content.open(Uri.parse("content://feiq.slow.open/source")));
                } catch (IOException error) { throw new AssertionError(error); }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            task.close();
            pending.get(1, TimeUnit.SECONDS);
        } finally {
            released.countDown();
            worker.shutdownNow();
            worker.awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test public void cancelDuringCopyFallbackPreflightReleasesPreparationWorker() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CountDownLatch entered = new CountDownLatch(1), released = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        ContentProvider provider = new ContentProvider() {
            public boolean onCreate() { return true; }
            private Cursor waitForCancel(CancellationSignal signal) {
                if (signal != null) signal.setOnCancelListener(() -> { cancelled.set(true); released.countDown(); });
                entered.countDown();
                try { released.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                if (signal != null) signal.throwIfCanceled();
                return null;
            }
            public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
                return waitForCancel(null);
            }
            @Override public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
                return waitForCancel(signal);
            }
            public String getType(Uri uri) { return "text/plain"; }
            public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
            public int update(Uri uri, ContentValues values, String where, String[] args) { return 0; }
            public int delete(Uri uri, String where, String[] args) { return 0; }
        };
        ProviderInfo info = new ProviderInfo();
        info.authority = "feiq.slow.copy";
        info.exported = info.grantUriPermissions = true;
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal(info.authority, provider);
        org.robolectric.android.controller.ServiceController<ChatService> controller =
                org.robolectric.Robolectric.buildService(ChatService.class).create();
        ChatService service = controller.get();
        LanNode.Transfer task = new LanNode.Transfer();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        java.lang.reflect.Method preflight = SendPreparationQueue.class.getDeclaredMethod(
                "preflightCopies", java.util.List.class, LanNode.Transfer.class);
        preflight.setAccessible(true);
        try {
            Future<?> pending = worker.submit(() -> {
                try { preflight.invoke(service.preparations,
                        java.util.Collections.singletonList(Uri.parse("content://feiq.slow.copy/source")), task); }
                catch (ReflectiveOperationException error) {
                    if (!task.isCancelled()) throw new AssertionError(error);
                }
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            task.close();
            pending.get(1, TimeUnit.SECONDS);
            assertTrue("取消没有传到临时副本预检提供方", cancelled.get());
            assertEquals(7, (int) worker.submit(() -> 7).get(1, TimeUnit.SECONDS));
        } finally {
            released.countDown();
            worker.shutdownNow();
            worker.awaitTermination(3, TimeUnit.SECONDS);
            controller.destroy();
            service.io.awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test public void cancelDuringSlowDocumentPreflightReleasesPreparationWorker() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CountDownLatch entered = new CountDownLatch(1), cancelled = new CountDownLatch(1);
        ContentProvider provider = new ContentProvider() {
            public boolean onCreate() { return true; }
            public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
                throw new AssertionError("文档预检必须传递取消信号");
            }
            @Override public Cursor query(Uri uri, String[] columns, Bundle args, CancellationSignal signal) {
                assertNotNull(signal);
                signal.setOnCancelListener(cancelled::countDown);
                entered.countDown();
                try {
                    assertTrue("用户取消后查询仍阻塞", cancelled.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException error) { throw new AssertionError(error); }
                signal.throwIfCanceled();
                throw new AssertionError("取消后仍继续处理文档");
            }
            public String getType(Uri uri) { return "text/plain"; }
            public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
            public int update(Uri uri, ContentValues values, String where, String[] args) {
                throw new UnsupportedOperationException();
            }
            public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
        };
        ProviderInfo info = new ProviderInfo();
        info.authority = "feiq.slow.documents";
        info.exported = info.grantUriPermissions = true;
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal(info.authority, provider);
        ResolveInfo resolve = new ResolveInfo();
        resolve.providerInfo = info;
        Shadows.shadowOf(context.getPackageManager()).addResolveInfoForIntent(
                new Intent(DocumentsContract.PROVIDER_INTERFACE), resolve);
        Uri uri = DocumentsContract.buildDocumentUri(info.authority, "source");
        context.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        LanNode.Transfer task = new LanNode.Transfer();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> preparing = worker.submit(() -> {
                assertThrows(IOException.class, () -> new DocumentSource(context, uri, task));
            });
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            task.close();
            preparing.get(2, TimeUnit.SECONDS);
            assertEquals(7, (int) worker.submit(() -> 7).get(1, TimeUnit.SECONDS));
        } finally {
            cancelled.countDown();
            worker.shutdownNow();
        }
    }
}
