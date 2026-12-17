package org.feiqlight.android;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.net.Uri;
import android.util.Log;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** 只回收访客新增的只读授权；其他功能接管后，授权转为长期保留。 */
final class DocumentGrants {
    private static final int SEND_LIMIT = 96;
    private static final Map<Context, DocumentGrants> INSTANCES = new WeakHashMap<>();
    private final ContentResolver resolver;
    private final SharedPreferences journal;
    private final SharedPreferences shares;
    private final Set<String> guestOwned;
    private final Map<Uri, Integer> references = new HashMap<>();

    static synchronized DocumentGrants get(Context context) {
        Context application = context.getApplicationContext();
        DocumentGrants grants = INSTANCES.get(application);
        if (grants == null) {
            grants = new DocumentGrants(application);
            INSTANCES.put(application, grants);
        }
        return grants;
    }

    private DocumentGrants(Context context) {
        resolver = context.getContentResolver();
        journal = context.getSharedPreferences("guest_uri_grants", Context.MODE_PRIVATE);
        guestOwned = new HashSet<>(journal.getStringSet("owned", new HashSet<>()));
        shares = GuestLink.index(context);
        // 进程重建时先核对持久分享，再释放上次选档或准备期间遗留的授权。
        releaseUnused();
    }

    synchronized void takePermanent(Uri uri, int flags) throws IOException {
        resolver.takePersistableUriPermission(uri, flags);
        retain(java.util.Collections.singleton(uri));
    }

    synchronized void tryTakeForSend(Uri uri) throws IOException {
        tryTakeForSend(java.util.Collections.singleton(uri));
    }

    synchronized void tryTakeForSend(Collection<Uri> uris) throws IOException {
        if (uris.isEmpty()) return;
        List<UriPermission> permissions = resolver.getPersistedUriPermissions();
        Set<Uri> heldUris = new HashSet<>();
        Set<Uri> readableUris = new HashSet<>();
        for (UriPermission permission : permissions) {
            heldUris.add(permission.getUri());
            if (permission.isReadPermission()) readableUris.add(permission.getUri());
        }
        for (Uri uri : new LinkedHashSet<>(uris)) {
            boolean readable = readableUris.stream().anyMatch(grant -> DocumentSource.covers(grant, uri));
            if (!readable && heldUris.size() < SEND_LIMIT) {
                try {
                    resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    heldUris.add(uri);
                    readableUris.add(uri);
                } catch (SecurityException unavailable) {
                    // 临时读取授权继续走现有的有界暂存副本，不消耗申请失败项的配额。
                }
            }
        }
        retain(uris);
    }

    synchronized void retain(Collection<Uri> uris) throws IOException {
        Set<String> next = new HashSet<>(guestOwned);
        for (String value : guestOwned) {
            Uri grant = Uri.parse(value);
            if (uris.stream().anyMatch(uri -> DocumentSource.covers(grant, uri))) next.remove(value);
        }
        if (!next.equals(guestOwned)) saveOwned(next);
    }

    synchronized Lease borrow(Collection<Uri> uris) throws IOException {
        Lease lease = new Lease();
        try {
            for (Uri uri : new LinkedHashSet<>(uris)) {
                List<UriPermission> permissions = resolver.getPersistedUriPermissions();
                Uri grant = permissions.stream()
                        .filter(p -> p.isReadPermission() && DocumentSource.covers(p.getUri(), uri))
                        .map(UriPermission::getUri).findFirst().orElse(null);
                if (grant == null) {
                    boolean existed = permissions.stream().anyMatch(p -> p.getUri().equals(uri));
                    if (!existed && permissions.size() >= SEND_LIMIT)
                        throw new IOException("文件授权已达 96 项，请减少所选文件或改选整个文件夹");
                    if (!existed) {
                        Set<String> next = new HashSet<>(guestOwned);
                        next.add(uri.toString());
                        // 先记所有权，再取得授权，进程意外结束后仍可回收。
                        saveOwned(next);
                    }
                    try {
                        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (SecurityException unavailable) {
                        throw new IOException("此来源无法保存读取授权，请选择本地文件或文件夹", unavailable);
                    }
                    grant = uri;
                }
                if (lease.uris.add(grant)) references.merge(grant, 1, Integer::sum);
            }
            return lease;
        } catch (IOException | RuntimeException error) {
            lease.close();
            throw error;
        }
    }

    private void saveOwned(Set<String> next) throws IOException {
        if (!journal.edit().putStringSet("owned", new HashSet<>(next)).commit()) {
            journal.edit().putStringSet("owned", new HashSet<>(guestOwned)).commit();
            throw new IOException("文件授权记录未保存，请检查存储空间后重试");
        }
        guestOwned.clear();
        guestOwned.addAll(next);
    }

    synchronized void releaseUnused() {
        if (guestOwned.isEmpty()) return;
        Set<Uri> saved = new HashSet<>();
        for (Object value : shares.getAll().values()) {
            if (!(value instanceof Set<?>)) continue;
            for (Object entry : (Set<?>) value) {
                if (entry instanceof String) saved.add(Uri.parse((String) entry));
            }
        }
        for (String value : new ArrayList<>(guestOwned)) {
            Uri uri = Uri.parse(value);
            if (references.containsKey(uri) || saved.stream().anyMatch(item -> DocumentSource.covers(uri, item))) continue;
            try {
                boolean held = resolver.getPersistedUriPermissions().stream()
                        .anyMatch(p -> p.isReadPermission() && p.getUri().equals(uri));
                if (held) resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                Set<String> next = new HashSet<>(guestOwned);
                next.remove(value);
                saveOwned(next);
            } catch (IOException | SecurityException failure) {
                // 保留所有权记录，下次选择或重启时重试，不触及原有授权。
                Log.w("FeiQ", "临时文件授权未能回收（" + failure.getClass().getSimpleName() + "）");
            }
        }
    }

    final class Lease implements AutoCloseable {
        private final Set<Uri> uris = new HashSet<>();
        private boolean closed;

        @Override public void close() {
            synchronized (DocumentGrants.this) {
                if (closed) return;
                closed = true;
                for (Uri uri : uris) {
                    int count = references.get(uri);
                    if (count == 1) references.remove(uri);
                    else references.put(uri, count - 1);
                }
                releaseUnused();
            }
        }
    }
}
