package org.feiqlight.android;

import android.content.SharedPreferences;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.json.JSONException;
import org.json.JSONObject;

/** 负责已接收文件统计、存储迁移、缓存清理与暂存残片回收。 */
final class StorageMaintenance {
    private final ChatService service;

    StorageMaintenance(ChatService service) {
        this.service = service;
    }

    ChatService.ReceivedReview receivedUsage() throws IOException {
        Map<File, String> locations = new LinkedHashMap<>();
        int guestFiles = 0;
        long bytes = 0;
        SharedPreferences guests = service.getSharedPreferences(
                "guest_received", ChatService.MODE_PRIVATE);
        for (File file : service.storage.receivedFiles()) {
            if (service.storage.exists(file)) {
                bytes += service.storage.bytes(file);
                locations.put(file, service.storage.cleanupVersion(file));
                if (file.getName().matches("[a-f0-9]{64}") && guests.contains(file.getName())) {
                    guestFiles++;
                }
            }
        }
        return new ChatService.ReceivedReview(locations, bytes, guestFiles);
    }

    void reviewReceivedFiles(Consumer<ChatService.ReceivedReview> done, Consumer<String> error) {
        service.queue(() -> {
            try {
                ChatService.ReceivedReview review = receivedUsage();
                service.main.post(() -> done.accept(review));
            } catch (IOException | RuntimeException failure) {
                service.main.post(() -> error.accept("无法统计已接收文件：" + failure.getMessage()));
            }
        });
    }

    void migrateReceivedFiles(Consumer<ChatService.Usage> done) {
        if (service.busy()) {
            service.showError("请先完成或取消文件任务");
            return;
        }
        Uri destination = service.storage.tree();
        service.queue(() -> {
            try {
                Map<File, Protocol.Attachment> files = new LinkedHashMap<>();
                for (ChatStore.FileTask row : service.store.fileTasks()) {
                    if (!row.message.outgoing) {
                        files.put(service.receivedFile(row.peer, row.message.number, row.file), row.file);
                    }
                }
                SharedPreferences guests = service.getSharedPreferences(
                        "guest_received", ChatService.MODE_PRIVATE);
                for (File file : service.storage.receivedFiles()) {
                    if (!file.isFile() || Files.isSymbolicLink(file.toPath())) continue;
                    if (files.containsKey(file)) continue;
                    String name = guests.getString(file.getName(), service.storage.originalName(file));
                    if (!Protocol.safeName(name)) name = file.getName() + ".bin";
                    Protocol.Attachment attachment = new Protocol.Attachment(0, name, file.length(), 0);
                    attachment.relativePath = service.storage.relativePath(file);
                    String metadata = guests.getString("meta:" + file.getName(), "");
                    if (!metadata.isEmpty()) {
                        attachment.relativePath = new JSONObject(metadata).optString("relativePath", null);
                    }
                    files.put(file, attachment);
                }
                files.entrySet().removeIf(entry -> !entry.getKey().isFile());
                service.main.post(() -> saveReceivedFiles(files, destination, done));
            } catch (IOException | RuntimeException | JSONException failure) {
                service.showError("无法读取待迁移文件：" + failure.getMessage());
            }
        });
    }

    void saveReceivedFiles(
            Map<File, Protocol.Attachment> files, Uri destination, Consumer<ChatService.Usage> done) {
        if (service.busy()) {
            service.showError("请先完成或取消文件任务");
            return;
        }
        service.transferJob(task -> {
            int moved = 0;
            int skipped = 0;
            long bytes = 0;
            for (Map.Entry<File, Protocol.Attachment> entry : files.entrySet()) {
                File file = entry.getKey();
                ChatService.checkTransfer(task);
                if (!service.receivedFileOperations.add(file)) {
                    skipped++;
                    continue;
                }
                try {
                    if (!file.isFile() || Files.isSymbolicLink(file.toPath())) {
                        skipped++;
                        continue;
                    }
                    Protocol.Attachment attachment = entry.getValue();
                    long length = file.length();
                    Uri saved = service.storage.save(
                            file, attachment.name, attachment.relativePath, task, destination);
                    String localName = file.getName();
                    service.main.post(() -> {
                        if (service.stopped) return;
                        String authority = service.getPackageName() + ".received";
                        for (ChatService.FileProgress progress : service.fileProgress.values()) {
                            if (progress.openUri != null
                                    && authority.equals(progress.openUri.getAuthority())
                                    && !progress.openUri.getPathSegments().isEmpty()
                                    && localName.equals(progress.openUri.getPathSegments().get(0))) {
                                progress.openUri = saved;
                            }
                        }
                    });
                    moved++;
                    bytes += length;
                } finally {
                    service.receivedFileOperations.remove(file);
                }
            }
            ChatService.Usage result = new ChatService.Usage(moved, bytes, 0);
            result.skipped = skipped;
            service.main.post(() -> {
                if (!service.stopped) {
                    service.changed();
                    service.notifyTransfers.run();
                    done.accept(result);
                }
            });
        }, () -> service.main.post(() -> {
            if (!service.stopped) {
                service.changed();
                service.notifyTransfers.run();
            }
        }), "", "迁移已取消，未完成的文件保留在应用内");
    }

    void clearFiles(ChatService.ReceivedReview review, Consumer<ChatService.Usage> done) {
        if (service.busy()) {
            service.showError("请先完成或取消文件任务");
            return;
        }
        service.transferJob(task -> {
            Set<File> deleted = new HashSet<>();
            int guestFiles = 0;
            int skipped = 0;
            long bytes = 0;
            ChatService.Usage result = null;
            SharedPreferences guests = service.getSharedPreferences(
                    "guest_received", ChatService.MODE_PRIVATE);
            try {
                for (Map.Entry<File, String> entry : review.locations.entrySet()) {
                    File file = entry.getKey();
                    ChatService.checkTransfer(task);
                    if (!service.receivedFileOperations.add(file)) continue;
                    try {
                        long length = service.storage.bytes(file);
                        if (!service.storage.deleteReviewed(file, entry.getValue(), task)) {
                            skipped++;
                            continue;
                        }
                        deleted.add(file);
                        bytes += length;
                        if (file.getName().matches("[a-f0-9]{64}") && guests.contains(file.getName())) {
                            guestFiles++;
                        }
                    } finally {
                        service.receivedFileOperations.remove(file);
                    }
                }
                ChatService.checkTransfer(task);
                result = new ChatService.Usage(deleted.size(), bytes, guestFiles);
                result.skipped = skipped;
            } finally {
                ChatService.Usage completed = result;
                // 部分文件删除后再取消或失败，也必须刷新那些已经删除的附件；数据库仍只在 I/O 队列访问。
                service.queue(() -> {
                    List<ChatStore.FileTask> rows = service.store.fileTasks();
                    service.main.post(() -> {
                        if (service.stopped) return;
                        for (File file : deleted) service.waiting.remove(file.getName());
                        for (ChatStore.FileTask row : rows) {
                            if (!row.message.outgoing
                                    && deleted.contains(
                                            service.receivedFile(row.peer, row.message.number, row.file))) {
                                service.fileProgress(
                                        row.peer, row.message.number, row.file.id, false, 0, "本机文件已删除", null);
                            }
                        }
                        service.changed();
                        service.notifyTransfers.run();
                        if (completed != null && !task.isCancelled()) done.accept(completed);
                    });
                });
            }
        }, () -> { }, "", "已取消，可重新操作");
    }

    void clearOffers(Consumer<ChatService.Usage> done) {
        service.transferJob(task -> {
            LanNode current = service.node;
            if (current != null) current.revokeOffers();
            File[] folders = service.directory("offers").listFiles();
            if (folders == null) throw new IOException("无法读取发送缓存");
            int count = 0;
            long bytes = 0;
            for (File folder : folders) {
                ChatService.checkTransfer(task);
                if (service.preparations.unpublishedCopies.contains(folder)) continue;
                if (folder.isDirectory()) {
                    File[] files = folder.listFiles();
                    if (files == null) throw new IOException("无法读取发送缓存");
                    for (File file : files) {
                        ChatService.checkTransfer(task);
                        if (!file.isFile()) continue;
                        long length = file.length();
                        if (Files.deleteIfExists(file.toPath())) {
                            count++;
                            bytes += length;
                        }
                    }
                }
                ChatService.checkTransfer(task);
                Files.deleteIfExists(folder.toPath());
            }
            ChatService.Usage result = new ChatService.Usage(count, bytes, 0);
            service.main.post(() -> {
                if (!service.stopped) done.accept(result);
            });
        }, () -> { }, "", "已取消，可重新操作");
    }

    void cleanStaging(LanNode current) throws IOException {
        if (current == null) return;
        File[] folders = service.directory("offers").listFiles();
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(7);
        if (folders != null) {
            for (File folder : folders) {
                if (folder.lastModified() >= cutoff || service.preparations.unpublishedCopies.contains(folder)) continue;
                File[] files = folder.listFiles();
                if (files == null || Arrays.stream(files).anyMatch(current::isOffered)) continue;
                for (File file : files) {
                    if (file.isFile()) Files.deleteIfExists(file.toPath());
                }
                Files.deleteIfExists(folder.toPath());
            }
        }
    }

    void cleanReceivedPartials() throws IOException {
        // 启动/选文件不能删除可恢复断点；只回收一天未写入的残片。
        File[] received = service.directory("received").listFiles();
        long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1);
        if (received != null) {
            for (File file : received) {
                if (file.getName().endsWith(".part")) LanNode.cleanExpiredPartial(file, cutoff);
            }
        }
    }
}
