package org.feiqlight.android.core;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.TimeUnit;

final class SourceDigest {
    private SourceDigest() { }
    static String hash(LanNode.Source source, LanNode.Transfer task) throws IOException {
        try (InputStream input = source.open(0)) { return hash(input, source.size(), task); }
    }
    static String hash(InputStream input, long total, LanNode.Transfer task) throws IOException {
        if (task != null) task.attachInput(input);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[262144];
            long read = 0, started = System.nanoTime(), last = started;
            TransferRate rate = new TransferRate(0);
            if (task != null && task.preparation != null) task.preparation.update(0, 0);
            while (true) {
                if (task != null && task.isCancelled()) throw new IOException("已取消发送准备");
                int count = input.read(buffer);
                if (count < 0) break;
                if (count > total - read) throw new IOException("来源文件在准备期间发生变化");
                read += count;
                digest.update(buffer, 0, count);
                long now = System.nanoTime();
                rate.update(read, (now - started) / 1000000.0);
                if (task != null && task.preparation != null && (now - last >= TimeUnit.MILLISECONDS.toNanos(150) || read == total)) {
                    task.preparation.update((int)(read * 100.0 / Math.max(1, total)), rate.bytesPerSecond());
                    last = now;
                }
            }
            if (read != total) throw new IOException("来源文件在准备期间发生变化");
            if (task != null && task.isCancelled()) throw new IOException("已取消发送准备");
            return SecureIdentity.hex(digest.digest());
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
        finally { if (task != null) task.detachInput(input); }
    }
}
