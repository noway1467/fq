package org.feiqlight.android;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;
import java.util.*;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.ReceiveRetry;
import org.feiqlight.android.core.SendRetry;

/** SQLite 中可从消息与逐项进度重建的附件索引；正文、授权与最终状态仍由原表提供。 */
final class FileTaskIndex {
    final ChatStore store;
    FileTaskIndex(ChatStore store) { this.store = store; }

    static void create(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE transfer_states ADD COLUMN retry_code INTEGER NOT NULL DEFAULT -1");
        try (Cursor old = db.rawQuery("SELECT DISTINCT state FROM transfer_states", null)) {
            List<String> labels = new ArrayList<>();
            while (old.moveToNext()) labels.add(old.getString(0));
            for (String label : labels) db.execSQL("UPDATE transfer_states SET retry_code=? WHERE state=?",
                    new Object[]{ReceiveRetry.legacy(label).code, label});
        }
        db.execSQL("CREATE TABLE attachment_tasks(task TEXT PRIMARY KEY, message_id INTEGER NOT NULL, file_id INTEGER NOT NULL,"
                + " seq INTEGER NOT NULL, peer TEXT NOT NULL, packet INTEGER NOT NULL, time INTEGER NOT NULL,"
                + " name_key TEXT NOT NULL, fallback INTEGER NOT NULL, retry_code INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX task_message ON attachment_tasks(message_id)");
        db.execSQL("CREATE INDEX task_page ON attachment_tasks(time DESC,packet DESC,peer,message_id DESC,seq)");
        db.execSQL("CREATE INDEX task_peer_page ON attachment_tasks(peer,time DESC,packet DESC,message_id DESC,seq)");
        db.execSQL("CREATE INDEX task_retry ON attachment_tasks(peer,retry_code,time)");
        db.execSQL("CREATE TRIGGER task_message_removed AFTER DELETE ON messages BEGIN "
                + "DELETE FROM attachment_tasks WHERE message_id=OLD.id; END");
        for (String event : new String[]{"INSERT", "UPDATE OF retry_code"}) {
            String name = event.equals("INSERT") ? "task_progress_added" : "task_progress_changed";
            db.execSQL("CREATE TRIGGER " + name + " AFTER " + event + " ON transfer_states BEGIN "
                    + "UPDATE attachment_tasks SET retry_code=NEW.retry_code WHERE task=NEW.task AND retry_code<>NEW.retry_code; END");
        }
        db.execSQL("CREATE TRIGGER task_progress_removed AFTER DELETE ON transfer_states BEGIN "
                + "UPDATE attachment_tasks SET retry_code=fallback WHERE task=OLD.task; END");
        try (Cursor rows = db.rawQuery("SELECT id,peer,packet,outgoing,time,state,files FROM messages WHERE files<>''", null)) {
            while (rows.moveToNext()) insert(db, rows.getLong(0), rows.getString(1), rows.getLong(2), rows.getInt(3) != 0,
                    rows.getLong(4), rows.getString(5), Protocol.parseStoredFiles(rows.getString(6)), Collections.emptyMap());
        }
    }

    static void replace(SQLiteDatabase db, long id, String peer, long packet, boolean outgoing,
            long time, String state, List<Protocol.Attachment> files) {
        String[] key = {Long.toString(id)};
        Map<Integer, Integer> positions = new HashMap<>();
        try (Cursor old = db.rawQuery("SELECT file_id,seq FROM attachment_tasks WHERE message_id=?", key)) {
            while (old.moveToNext()) positions.put(old.getInt(0), old.getInt(1));
        }
        if (!positions.isEmpty()) db.delete("attachment_tasks", "message_id=?", key);
        insert(db, id, peer, packet, outgoing, time, state, files, positions);
    }

    static void insert(SQLiteDatabase db, long id, String peer, long packet, boolean outgoing,
            long time, String state, List<Protocol.Attachment> files, Map<Integer, Integer> positions) {
        if (files.isEmpty()) return;
        boolean invitation = !outgoing && !"已导入记录".equals(state)
                && !IncomingOfferCompletion.ended(IncomingOfferCompletion.resolveIncomingState(null, false, state));
        int fallback = invitation ? ReceiveRetry.INVITATION.code : ReceiveRetry.STOPPED.code;
        String sql = "INSERT INTO attachment_tasks(task,message_id,file_id,seq,peer,packet,time,fallback,retry_code,name_key)"
                + " VALUES(?1,?2,?3,?4,?5,?6,?7,?8,coalesce((SELECT retry_code FROM transfer_states WHERE task=?1),?8),?9)";
        try (SQLiteStatement insert = db.compileStatement(sql)) {
            insert.bindLong(2, id); insert.bindString(5, peer); insert.bindLong(6, packet);
            insert.bindLong(7, time); insert.bindLong(8, fallback);
            int next = positions.isEmpty() ? 0 : Collections.max(positions.values()) + 1;
            Set<Integer> seen = new HashSet<>();
            for (Protocol.Attachment attachment : files) {
                int file = attachment.id;
                if (!seen.add(file)) continue;
                Integer position = positions.get(file);
                insert.bindString(1, ChatService.fileKey(peer, packet, file, outgoing));
                insert.bindString(9, attachment.name.toLowerCase(Locale.ROOT));
                insert.bindLong(3, file); insert.bindLong(4, position == null ? next++ : position); insert.executeInsert();
            }
        }
    }

    Map<String, Long> sources() {
        Map<String, Long> result = new HashMap<>();
        try (Cursor rows = store.getReadableDatabase().rawQuery("SELECT peer,max(time) FROM attachment_tasks GROUP BY peer", null)) {
            while (rows.moveToNext()) result.put("peer:" + rows.getString(0), rows.getLong(1));
        }
        return result;
    }

    static final class RetryCursor {
        final long time;
        final long messageId;
        final int ordinal;

        RetryCursor(long time, long messageId, int ordinal) {
            this.time = time;
            this.messageId = messageId;
            this.ordinal = ordinal;
        }

        int compareTo(ChatStore.FileTask task) {
            int cmp = Long.compare(time, task.message.time);
            if (cmp != 0) return cmp;
            cmp = Long.compare(messageId, task.messageId);
            if (cmp != 0) return cmp;
            return Integer.compare(ordinal, task.ordinal);
        }
    }

    List<ChatStore.FileTask> page(String peer, TaskPageQuery.Key after, int limit) {
        return read(peer, null, after, null, limit, "", Collections.emptyList());
    }

    List<ChatStore.FileTask> searchPage(String peer, TaskPageQuery.Key after, int limit, String word, List<String> matchingPeers) {
        return read(peer, null, after, null, limit, word, matchingPeers);
    }

    List<ChatStore.FileTask> retry(String peer, boolean automatic) {
        return read(peer, automatic, null, null, -1, "", Collections.emptyList());
    }

    List<ChatStore.FileTask> retryPage(String peer, boolean automatic, RetryCursor after, int limit) {
        if (limit < 1) throw new IllegalArgumentException("limit");
        return read(peer, automatic, null, after, limit, "", Collections.emptyList());
    }

    Set<String> retryCandidates(String peer, Map<String, ChatService.FileProgress> progress) {
        // 分页摘要先按索引缩小范围，避免每次翻页都对全部历史逐项访问文件提供方。
        Set<String> keys = new HashSet<>();
        String sql = "SELECT a.task,m.outgoing,m.send_retry,m.state FROM attachment_tasks a"
                + " JOIN messages m ON m.id=a.message_id WHERE (m.outgoing=1 OR a.retry_code IN (-1,?,?))";
        List<String> args = new ArrayList<>();
        args.add(Integer.toString(ReceiveRetry.INTERRUPTED.code));
        args.add(Integer.toString(ReceiveRetry.ACTIVE.code));
        if (peer != null) {
            sql += " AND a.peer=?";
            args.add(peer);
        }
        LanNode.Message outgoing = new LanNode.Message();
        outgoing.outgoing = true;
        try (Cursor cursor = store.getReadableDatabase().rawQuery(sql, args.toArray(new String[0]))) {
            while (cursor.moveToNext()) {
                if (cursor.getInt(1) != 0) {
                    String label = cursor.getString(3);
                    SendRetry.persisted(cursor.getInt(2), label).set(outgoing, label);
                    if (!outgoing.canRetry()) continue;
                }
                keys.add(cursor.getString(0));
            }
        }
        progress.forEach((key, sample) -> {
            if (sample.retryPolicy == ReceiveRetry.INTERRUPTED) keys.add(key);
        });
        return keys;
    }

    List<ChatStore.FileTask> selected(Set<String> chosen) {
        List<String> keys = new ArrayList<>(chosen);
        List<ChatStore.FileTask> selected = new ArrayList<>();
        // 沿用历史查询的分批参数预算，选择跨越多少页都只加载实际勾选的附件。
        for (int offset = 0; offset < keys.size(); offset += 400) {
            List<String> chunk = keys.subList(offset, Math.min(offset + 400, keys.size()));
            String slots = String.join(",", Collections.nCopies(chunk.size(), "?"));
            String sql = "SELECT message_id,file_id,task,seq FROM attachment_tasks WHERE task IN (" + slots + ")";
            selected.addAll(readRows(sql, chunk, null));
        }
        return selected;
    }

    private List<ChatStore.FileTask> read(String peer, Boolean retry, TaskPageQuery.Key after,
            RetryCursor retryAfter, int limit, String word, List<String> matchingPeers) {
        List<String> args = new ArrayList<>();
        String sql = "SELECT message_id,file_id,task,seq FROM attachment_tasks WHERE 1=1";
        if (peer != null) { sql += " AND peer=?"; args.add(peer); }
        if (!word.isEmpty() && matchingPeers.size() <= 400) {
            sql += " AND (instr(name_key,?)>0";
            args.add(word);
            if (!matchingPeers.isEmpty()) {
                sql += " OR peer IN (" + String.join(",", Collections.nCopies(matchingPeers.size(), "?")) + ")";
                args.addAll(matchingPeers);
            }
            sql += ")";
        }
        if (after != null) {
            sql += " AND time<=? AND (time<? OR packet<? OR packet=? AND (peer>? OR peer=? AND "
                    + "(message_id<? OR message_id=? AND seq>?)))";
            String time = Long.toString(after.time), packet = Long.toString(after.packet), id = Long.toString(after.messageId);
            Collections.addAll(args, time, time, packet, packet, after.peer, after.peer, id, id, Integer.toString(after.ordinal));
        }
        if (retry != null) {
            sql += " AND retry_code IN (?,?,?" + (retry ? ",?" : "") + ") AND task LIKE '%/false'";
            args.add("-1"); args.add(Integer.toString(ReceiveRetry.INTERRUPTED.code)); args.add(Integer.toString(ReceiveRetry.ACTIVE.code));
            if (retry) args.add(Integer.toString(ReceiveRetry.INVITATION.code));
            if (retryAfter != null) {
                sql += " AND (time>? OR (time=? AND (message_id>? OR (message_id=? AND seq>?))))";
                String t = Long.toString(retryAfter.time);
                String mid = Long.toString(retryAfter.messageId);
                Collections.addAll(args, t, t, mid, mid, Integer.toString(retryAfter.ordinal));
            }
        }
        sql += retry == null ? " ORDER BY time DESC,packet DESC,peer,message_id DESC,seq" : " ORDER BY time,message_id,seq";
        if (limit >= 0) { sql += " LIMIT ?"; args.add(Integer.toString(limit)); }
        return readRows(sql, args, retry);
    }

    private List<ChatStore.FileTask> readRows(String sql, List<String> args, Boolean retry) {
        SQLiteDatabase db = store.getReadableDatabase();
        List<ChatStore.FileTask> result = new ArrayList<>();
        // 同一读快照内按消息分组水合。大量同批附件共用一次正文解码。
        db.beginTransactionNonExclusive();
        try (Cursor rows = db.rawQuery(sql, args.toArray(new String[0]))) {
            Set<String> canceled = store.incomingCancellationSet();
            while (rows.moveToNext()) {
                Map<Long, Map<Integer, Integer>> ids = new LinkedHashMap<>();
                List<String> keys = new ArrayList<>();
                do {
                    ids.computeIfAbsent(rows.getLong(0), unused -> new LinkedHashMap<>()).put(rows.getInt(1), rows.getInt(3));
                    keys.add(rows.getString(2));
                } while (keys.size() < 256 && rows.moveToNext());
                Map<String, ChatStore.TransferState> progress = store.transfersByKeys(keys);
                Map<Long, List<ChatStore.FileTask>> grouped = new HashMap<>();
                String slots = String.join(",", Collections.nCopies(ids.size(), "?"));
                String[] messageIds = ids.keySet().stream().map(String::valueOf).toArray(String[]::new);
                try (Cursor messages = db.rawQuery("SELECT " + ChatStore.MESSAGE_COLUMNS + ",peer FROM messages WHERE id IN ("
                        + slots + ")", messageIds)) {
                    while (messages.moveToNext()) {
                        long id = messages.getLong(7);
                        String owner = messages.getString(messages.getColumnIndexOrThrow("peer"));
                        LanNode.Message message = ChatStore.messageAt(messages);
                        Map<Integer, Protocol.Attachment> files = new HashMap<>();
                        for (Protocol.Attachment file : message.files) files.put(file.id, file);
                        List<ChatStore.FileTask> tasks = new ArrayList<>();
                        for (Map.Entry<Integer, Integer> selected : ids.get(id).entrySet()) {
                            Protocol.Attachment file = files.get(selected.getKey());
                            if (file == null) throw new IllegalStateException("附件索引与消息不一致");
                            ChatStore.FileTask task = new ChatStore.FileTask(owner, message, file);
                            task.messageId = id;
                            task.ordinal = selected.getValue();
                            String key = ChatService.fileKey(owner, message.number, file.id, message.outgoing);
                            task.savedProgress = ChatStore.mergeTransferState(key, message.outgoing, progress.get(key),
                                    !message.outgoing && ChatStore.isCanceledKey(canceled, owner, message.number, file.id), message.state);
                            if (retry == null || task.retryPolicy().eligible(retry)) tasks.add(task);
                        }
                        grouped.put(id, tasks);
                    }
                }
                for (long id : ids.keySet()) result.addAll(grouped.get(id));
                if (rows.isAfterLast()) break;
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        return result;
    }
}
