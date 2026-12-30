package org.feiqlight.android;

import android.net.Uri;
import java.io.File;
import java.util.*;
import org.feiqlight.android.ChatService.ChatPage;
import org.feiqlight.android.ChatService.FileProgress;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;

final class ChatPageResolver {
    private final ChatService service;

    ChatPageResolver(ChatService service) { this.service=service; }

    private final Map<String,int[]> mediaSizes=new LinkedHashMap<String,int[]>(64,.75f,true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String,int[]> entry){return size()>512;}
    };
    private int[] mediaSize(Uri uri) {
        String key=uri.toString();
        synchronized(mediaSizes){int[] cached=mediaSizes.get(key);if(cached!=null)return cached;}
        int[] size=MediaPreview.bounds(service,uri);
        if(size!=null)synchronized(mediaSizes){mediaSizes.put(key,size);}
        return size;
    }
    ChatPage resolve(
            ChatStore store, ReceivedStorage storage, String peer, List<LanNode.Message> rows,
            Map<String, FileProgress> progress, java.util.function.BooleanSupplier current, boolean measureMedia) {
        ChatPage page = new ChatPage(rows, progress);
        if (!current.getAsBoolean()) return page;
        // 批量补齐被内存缓存淘汰的状态与已提交入站取消，数据库读取始终留在后台。
        Map<String, ChatStore.TransferState> savedStates = store.resolveMessageTransfers(peer, rows);
        for (LanNode.Message message : rows) {
            for (int index = 0; index < message.files.size(); index++) {
                if (!current.getAsBoolean()) return page;
                Protocol.Attachment file = message.files.get(index);
                Uri uri;
                String key = ChatService.fileKey(peer, message.number, file.id, message.outgoing);
                ChatStore.TransferState saved = savedStates.get(key);
                if (saved != null) {
                    FileProgress existing = progress.get(key);
                    FileProgress durable = saved.snapshot();
                    progress.put(key, IncomingOfferCompletion.displayProgress(message.outgoing, durable, existing));
                }
                if (message.outgoing) uri = storage.outgoingUri(message, index);
                else {
                    File local = service.receivedFile(peer, message.number, file);
                    uri = local.isFile() ? ReceivedFileProvider.uri(service, local, file.name) : storage.existingSaved(local);
                    if (uri == null && storage.saved(local) != null) page.unavailable.add(key);
                }
                page.files.put(key, uri);
                // 只有聊天气泡需要按原图比例预排版，历史分类的固定网格由可见项自行解码。
                if (measureMedia && uri != null && MediaPreview.supported(file.name) && !MediaPreview.video(file.name)) {
                    int[] size = mediaSize(uri);
                    if (size != null) page.media.put(key, size);
                }
            }
        }
        return page;
    }
}
