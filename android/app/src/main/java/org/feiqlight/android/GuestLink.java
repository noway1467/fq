package org.feiqlight.android;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.StoreZipWriter;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** 索引提交后分享才可恢复。文件只记录创建时已经授权的条目，恢复时不再枚举目录。 */
final class GuestLink {
    final String id;
    final String token;
    final int port;
    final long until;
    final String network;
    final boolean upload, text;
    private final JSONArray files;

    private GuestLink(String id, JSONObject data) throws JSONException, IOException {
        this.id = id;
        token = data.getString("token");
        port = data.getInt("port");
        until = data.getLong("until");
        network = data.getString("network");
        upload = data.getBoolean("upload");
        text = data.getBoolean("text");
        files = data.getJSONArray("files");
        if (!token.matches("[a-f0-9]{64}") || port <= 0 || port > 65535 || files.length() > StoreZipWriter.MAX_ENTRIES)
            throw new IOException("分享记录格式无效");
    }

    static SharedPreferences index(Context context) {
        return context.getSharedPreferences("guest_links", Context.MODE_PRIVATE);
    }

    private static File file(Context context, String id) throws IOException {
        if (!id.matches("[a-f0-9-]{36}")) throw new IOException("分享记录标识无效");
        return new File(context.getNoBackupFilesDir(), "guest-" + id + ".json");
    }

    static GuestLink read(Context context, String id) throws IOException, JSONException {
        byte[] bytes = Files.readAllBytes(file(context, id).toPath());
        return new GuestLink(id, new JSONObject(new String(bytes, StandardCharsets.UTF_8)));
    }

    static GuestLink prepare(Context context, GuestTransfer server, LanNetwork route,
                             List<LanNode.Source> sources) throws IOException, JSONException {
        JSONArray files = new JSONArray();
        for (LanNode.Source source : sources) {
            DocumentSource document = (DocumentSource) source;
            files.put(new JSONObject().put("uri", source.key()).put("relative", document.relativePath())
                    .put("name", source.name()).put("size", source.size()).put("modified", source.modified())
                    .put("identity", document.identityKey()));
        }
        JSONObject data = new JSONObject().put("token", server.token).put("port", server.port()).put("until", server.until)
                .put("network", server.loopback ? "loopback" : route.guestNetworkKey()).put("upload", server.allowUpload)
                .put("text", server.allowText).put("files", files);
        GuestLink link = new GuestLink(UUID.randomUUID().toString(), data);
        try (FileOutputStream output = new FileOutputStream(file(context, link.id))) {
            output.write(data.toString().getBytes(StandardCharsets.UTF_8));
            output.getFD().sync();
        } catch (IOException failure) {
            link.discard(context);
            throw failure;
        }
        return link;
    }

    void publish(Context context, List<Uri> selection) throws IOException {
        Set<String> uris = new HashSet<>();
        for (Uri uri : selection) uris.add(uri.toString());
        SharedPreferences store = index(context);
        if (!store.edit().putStringSet(id, uris).commit()) {
            store.edit().remove(id).commit();
            throw new IOException("分享记录未保存，请检查存储空间");
        }
    }

    void revoke(Context context) throws IOException {
        SharedPreferences store = index(context);
        Set<String> previous = store.getStringSet(id, null);
        if (previous == null) return;
        if (!store.edit().remove(id).commit()) {
            store.edit().putStringSet(id, previous).commit();
            throw new IOException("分享未结束，请检查存储空间后重试");
        }
        discard(context);
        DocumentGrants.get(context).releaseUnused();
    }

    void discard(Context context) {
        try { Files.deleteIfExists(file(context, id).toPath()); }
        catch (IOException error) { android.util.Log.w("FeiQ", "分享记录清理失败"); }
    }

    GuestTransfer reopen(Context context, LanNetwork route, LanNode.Transfer task) throws IOException, JSONException {
        List<LanNode.Source> sources = new ArrayList<>();
        Map<String, String> relatives = new HashMap<>();
        for (int i = 0; i < files.length(); i++) {
            ChatService.checkTransfer(task);
            JSONObject saved = files.getJSONObject(i);
            Uri uri = Uri.parse(saved.getString("uri"));
            DocumentSource source = new DocumentSource(context, uri, task);
            if (!source.name().equals(saved.getString("name")) || source.size() != saved.getLong("size")
                    || source.modified() != saved.getLong("modified") || !source.identityKey().equals(saved.getString("identity")))
                throw new IOException("分享文件已变化，请重新选择");
            sources.add(source);
            if (saved.has("relative")) relatives.put(source.key(), saved.getString("relative"));
        }
        ChatService.checkTransfer(task);
        return new GuestTransfer(context, sources, relatives, upload, route == null, route, text, this);
    }
}
