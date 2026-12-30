package org.feiqlight.android;

import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.feiqlight.android.ChatStore.OutgoingCandidate;
import org.feiqlight.android.ChatStore.OutgoingCursor;
import org.feiqlight.android.ChatStore.OutgoingStopCommit;
import org.feiqlight.android.ChatStore.TransferState;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.ReceiveRetry;
import org.feiqlight.android.core.SendRetry;

/** 与 ChatStore 共用同一连接与串行队列，统一重试候选、停止事务和启动时的邀请核对。 */
final class OutgoingRetryStore {
    private final ChatStore store;

    OutgoingRetryStore(ChatStore store) {
        this.store = store;
    }

    private static String retryQuery(boolean recoverLegacyIdentityFailure) {
        String codes = Integer.toString(SendRetry.RETRYABLE.code);
        if (recoverLegacyIdentityFailure) codes += "," + SendRetry.LEGACY_IDENTITY.code;
        return "SELECT " + ChatStore.MESSAGE_COLUMNS + " FROM messages WHERE peer=? AND outgoing=1"
                + " AND send_retry IN (" + codes + ")";
    }

    List<OutgoingCandidate> page(
            String peer, OutgoingCursor after, int limit, boolean recoverLegacyIdentityFailure) {
        if (limit < 1) throw new IllegalArgumentException("limit");
        List<OutgoingCandidate> messages = new ArrayList<>();
        List<String> args = new ArrayList<>();
        args.add(peer);
        String sql = retryQuery(recoverLegacyIdentityFailure);
        if (after != null) {
            sql += " AND (time>? OR (time=? AND id>?))";
            String t = Long.toString(after.time);
            args.add(t);
            args.add(t);
            args.add(Long.toString(after.rowId));
        }
        sql += " ORDER BY time,id LIMIT ?";
        args.add(Integer.toString(limit));
        try (Cursor cursor = store.getReadableDatabase().rawQuery(sql, args.toArray(new String[0]))) {
            while (cursor.moveToNext()) {
                messages.add(new OutgoingCandidate(cursor.getLong(7), ChatStore.messageAt(cursor)));
            }
        }
        return messages;
    }

    List<LanNode.Message> eligible(String peer, int limit, Predicate<LanNode.Message> eligible,
            boolean recoverLegacyIdentityFailure) {
        List<LanNode.Message> messages = new ArrayList<>();
        // 额度只约束可执行任务，已耗尽重试次数的旧记录不能堵住后续消息。
        String sql = retryQuery(recoverLegacyIdentityFailure) + " ORDER BY time,id";
        try (Cursor cursor = store.getReadableDatabase().rawQuery(sql, new String[]{peer})) {
            while (messages.size() < limit && cursor.moveToNext()) {
                LanNode.Message message = ChatStore.messageAt(cursor);
                if (eligible.test(message)) messages.add(message);
            }
        }
        return messages;
    }

    OutgoingStopCommit commitStop(String peer, long packet, int[] changedIds, Map<Integer, String> confirmed) {
        Set<Integer> changed = new HashSet<>();
        if (changedIds != null) {
            for (int id : changedIds) changed.add(id);
        }
        OutgoingStopCommit skipped = new OutgoingStopCommit(false, Collections.emptyList(), Collections.emptySet());
        SQLiteDatabase db = store.getWritableDatabase();
        List<TransferState> written = new ArrayList<>();
        db.beginTransactionNonExclusive();
        try {
            LanNode.Message latest = store.findMessage(peer, packet, true);
            if (latest == null || !latest.canRetry() || latest.files.isEmpty()) return skipped;
            if (changedIds != null && latest.files.stream().noneMatch(file -> changed.contains(file.id))) return skipped;
            for (Protocol.Attachment file : latest.files) {
                String key = ChatService.fileKey(peer, packet, file.id, true);
                String state = confirmed.get(file.id);
                if (state == null) state = changed.contains(file.id) ? "原附件已改变" : "已取消发送";
                int percent = "对方已校验保存".equals(state) ? 100 : 0;
                if (store.writeTransfer(db, key, peer, packet, percent, state, false, ReceiveRetry.STOPPED)) {
                    written.add(new TransferState(key, percent, state));
                }
            }
            ContentValues values = new ContentValues();
            values.put("state", changedIds == null ? "已取消发送" : LanNode.Message.SOURCE_CHANGED);
            values.put("send_retry", SendRetry.STOPPED.code);
            int updated = db.update("messages", values, "peer=? AND packet=? AND outgoing=1",
                    new String[]{peer, Long.toString(packet)});
            if (updated != 1) return skipped;
            db.setTransactionSuccessful();
            return new OutgoingStopCommit(true, written, changed);
        } finally {
            db.endTransaction();
        }
    }

    Map<String, String> offerStates() {
        Map<String, String> states = new HashMap<>();
        for (TransferState state : store.transfers()) {
            if (!state.key.endsWith("/true")) continue;
            states.put(state.key, state.state);
            if ("原附件已改变".equals(state.state)) {
                int end = state.key.lastIndexOf('/', state.key.length() - "/true".length() - 1);
                if (end >= 0) states.put(state.key.substring(0, end), LanNode.Message.SOURCE_CHANGED);
            }
        }
        String sql = "SELECT peer,packet,state FROM messages WHERE outgoing=1 AND state IN (?,?)";
        String[] args = {LanNode.Message.SOURCE_CHANGED, "已取消发送"};
        try (Cursor cursor = store.getReadableDatabase().rawQuery(sql, args)) {
            while (cursor.moveToNext()) {
                states.put(cursor.getString(0) + "/" + cursor.getLong(1), cursor.getString(2));
            }
        }
        return states;
    }
}
