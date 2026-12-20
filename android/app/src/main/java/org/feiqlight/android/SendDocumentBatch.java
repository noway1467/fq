package org.feiqlight.android;

import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;

/** 短期授权在本地复制结束时归还。准备批次拥有未提交的副本，提交后交给文件邀请。 */
final class SendDocumentBatch {
    static final long CAPTURE_LIMIT = 1024L * 1024 * 1024;
    private final ChatService service;
    private final List<Uri> uris;
    private final String mime;
    private final Runnable release;
    private final AtomicBoolean released = new AtomicBoolean();
    private final LanNode.Transfer reading = new LanNode.Transfer();
    private final Map<Uri, File> copies = new HashMap<>();
    final List<Uri> temporary = new ArrayList<>();
    private long capturedBytes;

    SendDocumentBatch(ChatService service, List<Uri> uris, String mime, Runnable release) throws IOException {
        this.service = service;
        this.uris = uris;
        this.mime = mime;
        this.release = release;
        List<UriPermission> grants = service.getContentResolver().getPersistedUriPermissions();
        for (Uri uri : uris) {
            if (uri == null || !"content".equals(uri.getScheme())) throw new IOException("请选择系统选择器授权的文件");
            if (mime != null || grants.stream().noneMatch(p -> p.isReadPermission() && DocumentSource.covers(p.getUri(), uri))) {
                temporary.add(uri);
            }
        }
    }

    void capture(SendPreparationQueue.Preparation item, Runnable submit, Runnable cleanup) {
        boolean offline = !item.node.networkAvailable() || item.trusted && !item.node.refreshSendTarget(item.target, item.epoch);
        boolean limitWaiting = offline || service.busy();
        if (offline && service.preparations.recovery.allowed(item)) item.waiting = true;
        item.capture = this;
        item.state = "正在暂存文件";
        long notice = service.transfers.dismissOutcome();
        service.changed();
        service.preparations.captureWorker.execute(() -> {
            String error = null;
            try {
                ChatService.checkTransfer(reading);
                service.cleanStaging();
                for (Uri uri : temporary) {
                    ChatService.checkTransfer(reading);
                    int position = copies.size() + 1;
                    reading.preparation = percent -> service.main.post(() -> {
                        if (item.capture == this && !item.canceled) {
                            item.state = "正在暂存 " + position + " / " + temporary.size() + " · " + percent + "%";
                            service.changed();
                        }
                    });
                    long free = limitWaiting ? CAPTURE_LIMIT - service.preparations.capturedBytes.get() : Long.MAX_VALUE;
                    File file = copy(uri, reading, free);
                    long length = file.length();
                    capturedBytes += length;
                    service.preparations.capturedBytes.addAndGet(length);
                }
                Map<Uri, Uri> preview = new HashMap<>();
                List<String> names = new ArrayList<>();
                for (Uri uri : uris.subList(0, Math.min(uris.size(), SendPreparationPreview.LIMIT))) {
                    File file = copies.get(uri);
                    names.add(file == null ? "" : file.getName());
                    if (file != null) preview.put(uri, ReceivedFileProvider.uri(service, file, file.getName()));
                }
                item.names = names;
                if (!item.canceled) service.preparations.drafts.write(item, true);
                Map<Uri, Uri> previewSources = Collections.unmodifiableMap(preview);
                service.main.post(() -> {
                    if (item.canceled || service.stopped) return;
                    item.previews = previewSources;
                    item.previewRevision++;
                });
            } catch (SecurityException expired) {
                error = "临时授权已失效，请重新选择文件或粘贴图片";
            } catch (FileNotFoundException missing) {
                error = "原文件不可用，请重新选择";
            } catch (IOException | RuntimeException failure) {
                error = "文件暂存失败：" + failure.getMessage();
            } finally {
                releaseGrant();
            }
            String result = error;
            service.main.post(() -> {
                item.capture = null;
                if (item.canceled || service.stopped || service.disconnecting || item.node != service.node) {
                    cleanup.run();
                } else if (result != null) {
                    item.failure = result;
                    cleanup.run();
                    service.transfers.completeOutcome(notice, item.peer, result);
                    service.showError(result);
                } else {
                    submit.run();
                }
                service.changed();
            });
        });
    }

    private void releaseGrant() {
        if (released.compareAndSet(false, true)) release.run();
    }

    void cancelCapture() {
        reading.close();
        releaseGrant();
    }

    List<LanNode.Source> directSources(LanNode.Transfer task, int first) throws IOException {
        if (!copies.isEmpty()) return Collections.emptyList();
        List<LanNode.Source> result = new ArrayList<>();
        for (Uri uri : uris.subList(first, uris.size())) {
            ChatService.checkTransfer(task);
            try {
                result.add(new DocumentSource(service, uri, task));
            } catch (IOException unstable) {
                ChatService.checkTransfer(task);
                return Collections.emptyList();
            }
        }
        return result;
    }

    List<Uri> uncopied(int first) {
        List<Uri> remaining = new ArrayList<>(uris.subList(first, uris.size()));
        remaining.removeAll(copies.keySet());
        return remaining;
    }

    File copy(Uri uri, LanNode.Transfer task, long budget) throws IOException {
        ChatService.checkTransfer(task);
        File offers = service.directory("offers");
        long available = LanNode.availableSpace(offers);
        long limit = Math.min(budget, available);
        String limitError = budget < available ? "待发临时文件合计超过 1 GiB，请减少所选文件"
                : "暂存空间不足，请释放空间或减少所选文件";
        String segment = uri.getLastPathSegment();
        String name = segment != null && Protocol.safeName(segment) ? segment : "文件";
        long declared = -1;
        try (SendContentAccess access = new SendContentAccess(service, task)) {
            String[] columns = {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
            try (Cursor cursor = access.query(uri, columns)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int size = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (size >= 0 && !cursor.isNull(size)) declared = cursor.getLong(size);
                    if (declared > limit) throw new IOException(limitError);
                    int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (column >= 0 && !cursor.isNull(column) && !cursor.getString(column).isEmpty()) name = cursor.getString(column);
                }
            } catch (IllegalArgumentException | UnsupportedOperationException unsupported) {
                if (mime == null) throw unsupported;
                name = "键盘表情";
            }
            if (mime != null) name = imageName(name);
            if (!Protocol.safeName(name)) throw new IOException("文件名称不安全或过长，请先重命名");
            File folder = new File(offers, UUID.randomUUID().toString());
            File file = new File(folder, name);
            service.preparations.unpublishedCopies.add(folder);
            if (!folder.mkdir()) {
                service.preparations.unpublishedCopies.remove(folder);
                throw new IOException("无法创建发送暂存目录");
            }
            copies.put(uri, file);
            long size = declared;
            if (task.preparation != null) task.preparation.stage("正在暂存 " + name);
            try (InputStream input = access.open(uri);
                 OutputStream output = new BufferedOutputStream(new FileOutputStream(file), 65536)) {
                service.copy(input, output, task, limit, limitError, bytes -> {
                    if (task.preparation != null && size > 0) task.preparation.update((int)Math.min(100, 100.0 * bytes / size));
                });
            }
            ChatService.checkTransfer(task);
            return file;
        }
    }

    private String imageName(String name) throws IOException {
        String extension;
        switch (mime) {
            case "image/png": extension = ".png"; break;
            case "image/jpeg": extension = ".jpg"; break;
            case "image/webp": extension = ".webp"; break;
            case "image/gif": extension = ".gif"; break;
            default: throw new IOException("输入法图片格式不支持");
        }
        if (!Protocol.safeName(name)) name = "键盘表情";
        String lower = name.toLowerCase(Locale.ROOT);
        if (!lower.endsWith(extension) && !(extension.equals(".jpg") && lower.endsWith(".jpeg"))) name += extension;
        return Protocol.safeName(name) ? name : "键盘表情" + extension;
    }

    List<File> files(int start, int end) {
        List<File> files = new ArrayList<>();
        for (Uri uri : uris.subList(start, end)) files.add(copies.get(uri));
        return files;
    }

    void discardUnsubmitted(int submitted) {
        for (int i = 0; i < uris.size(); i++) {
            File file = copies.get(uris.get(i));
            if (file == null) continue;
            File folder = file.getParentFile();
            try {
                if (i >= submitted) {
                    Files.deleteIfExists(file.toPath());
                    Files.deleteIfExists(folder.toPath());
                }
            } catch (IOException failure) {
                service.showError("暂存副本未能清除，请在设置中清理发送缓存");
            } finally {
                service.preparations.unpublishedCopies.remove(folder);
            }
        }
        service.preparations.capturedBytes.addAndGet(-capturedBytes);
    }
}
