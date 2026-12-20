package org.feiqlight.android;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.feiqlight.android.core.LanNode;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** 只保存来源与原接收身份；冷启动恢复成草稿，不恢复运行中的发送任务。 */
final class SendPreparationDrafts {
    private final ChatService service;
    // 邀请提交回调在发送线程同步执行，普通文字与其他批次不能消费这份草稿。
    final ThreadLocal<SendPreparationQueue.Preparation> committing = new ThreadLocal<>();

    SendPreparationDrafts(ChatService service) {
        this.service = service;
    }

    static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE preparation_drafts (id TEXT PRIMARY KEY, peer TEXT NOT NULL, payload TEXT NOT NULL)");
    }

    void write(SendPreparationQueue.Preparation item, boolean update) throws IOException {
        try {
            JSONObject data = new JSONObject();
            LanNode.Peer peer = item.target;
            data.put("endpoint", peer.endpoint.getAddress().getHostAddress() + ":" + peer.endpoint.getPort());
            data.put("login", peer.login);
            data.put("host", peer.host);
            data.put("name", peer.name);
            data.put("group", peer.group);
            data.put("device", peer.deviceId);
            data.put("fingerprint", peer.fingerprint);
            data.put("title", item.title);
            data.put("tree", item.tree == null ? null : item.tree.toString());
            data.put("mime", item.mime);
            JSONArray sources = new JSONArray();
            for (Uri uri : item.uris) sources.put(uri.toString());
            data.put("uris", sources);
            if (!item.names.isEmpty()) data.put("names", new JSONArray(item.names));
            if (item.reply != null) {
                JSONObject reply = new JSONObject();
                reply.put("packet", item.reply.number);
                reply.put("outgoing", item.reply.outgoing);
                reply.put("text", ChatService.replySummary(item.reply));
                data.put("reply", reply);
            }
            ContentValues values = new ContentValues();
            values.put("id", item.id);
            values.put("peer", item.peer);
            values.put("payload", data.toString());
            SQLiteDatabase db = service.store.getWritableDatabase();
            if (update) {
                // 补全临时授权失效后仍需展示的文件名，已取消或提交的行不能重新插入。
                db.update("preparation_drafts", values, "id=?", new String[]{item.id});
                return;
            }
            db.beginTransaction();
            try {
                service.store.peer(peer);
                db.insertOrThrow("preparation_drafts", null, values);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (JSONException | RuntimeException error) {
            throw new IOException("未发送草稿未保存，请检查存储空间后重试", error);
        }
    }

    void remove(String id) {
        service.store.getWritableDatabase().delete("preparation_drafts", "id=?", new String[]{id});
    }

    void committed(LanNode.Peer peer, LanNode.Message message) {
        SendPreparationQueue.Preparation item = committing.get();
        if (item == null || !item.peer.equals(peer.id()) || message.files.isEmpty()) return;
        if (item.canceled) throw new IllegalStateException("发送已停止");
        // 与正式消息共用 SQLite 事务；失败时两者都保留，成功后重启不会再次出现整批草稿。
        remove(item.id);
    }

    List<SendPreparationQueue.Preparation> load() throws IOException {
        List<SendPreparationQueue.Preparation> result = new ArrayList<>();
        Exception firstError = null;
        try (Cursor rows = service.store.getReadableDatabase().rawQuery(
                "SELECT id,peer,payload FROM preparation_drafts ORDER BY rowid", null)) {
            while (rows.moveToNext()) {
                String id = rows.getString(0);
                String peerId = rows.getString(1);
                String payload = rows.getString(2);
                try {
                    result.add(parse(id, peerId, payload));
                } catch (JSONException | IOException | RuntimeException error) {
                    if (firstError == null) firstError = error;
                }
            }
        } catch (RuntimeException error) {
            throw new IOException("未发送草稿读取失败，原记录保留", error);
        }
        if (firstError != null) {
            service.fail(new IOException("部分未发送草稿无法恢复，原记录已保留", firstError));
        }
        return result;
    }

    private SendPreparationQueue.Preparation parse(String id, String peerId, String payload)
            throws JSONException, IOException {
        JSONObject data = new JSONObject(payload);
        LanNode.Peer peer = new LanNode.Peer(LanNode.endpoint(data.getString("endpoint")),
                data.optString("login", ""), data.optString("host", ""),
                data.optString("name", ""), data.optString("group", ""));
        peer.conversationId = peerId;
        peer.deviceId = data.optString("device", null);
        peer.fingerprint = data.optString("fingerprint", null);
        JSONArray sources = data.getJSONArray("uris");
        List<Uri> uris = new ArrayList<>();
        for (int i = 0; i < sources.length(); i++) {
            if (sources.isNull(i)) throw new JSONException("缺少文件来源");
            uris.add(Uri.parse(sources.getString(i)));
        }
        LanNode.Message reply = null;
        if (!data.isNull("reply")) {
            JSONObject saved = data.getJSONObject("reply");
            reply = new LanNode.Message();
            reply.number = saved.getLong("packet");
            reply.outgoing = saved.getBoolean("outgoing");
            reply.text = saved.getString("text");
        }
        Uri tree = data.isNull("tree") ? null : Uri.parse(data.getString("tree"));
        if (tree == null && uris.isEmpty()) throw new JSONException("缺少草稿来源");
        SendPreparationQueue.Preparation item = new SendPreparationQueue.Preparation(
                service, peer, data.getString("title"), tree == null ? uris.size() : 1, id, reply);
        item.uris = uris;
        JSONArray names = data.optJSONArray("names");
        if (names != null) {
            item.names = new ArrayList<>();
            for (int i = 0; i < names.length(); i++) item.names.add(names.getString(i));
        }
        item.tree = tree;
        item.mime = data.optString("mime", null);
        item.phase = SendPreparationQueue.Phase.DRAFT;
        item.state = "未发送 · 重启已中断";
        return item;
    }
}
