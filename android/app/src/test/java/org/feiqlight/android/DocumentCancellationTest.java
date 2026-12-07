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
