package org.feiqlight.android;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import org.feiqlight.android.core.LanNode;

/** 临时复制也可能等待远端文档提供方；取得流之前就登记取消。 */
final class SendContentAccess implements AutoCloseable {
    private final ContentResolver resolver;
    private final LanNode.Transfer task;
    private final CancellationSignal signal = new CancellationSignal();
    private final Closeable cancel = signal::cancel;

    SendContentAccess(Context context, LanNode.Transfer task) throws IOException {
        resolver = context.getContentResolver();
        this.task = task;
        task.attachInput(cancel);
    }

    Cursor query(Uri uri, String[] columns) {
        return resolver.query(uri, columns, null, signal);
    }

    InputStream open(Uri uri) throws IOException {
        AssetFileDescriptor descriptor = resolver.openAssetFileDescriptor(uri, "r", signal);
        if (descriptor == null) throw new IOException("文件来源不可读");
        try {
            return descriptor.createInputStream();
        } catch (IOException | RuntimeException error) {
            descriptor.close();
            throw error;
        }
    }

    @Override public void close() { task.detachInput(cancel); }
}
