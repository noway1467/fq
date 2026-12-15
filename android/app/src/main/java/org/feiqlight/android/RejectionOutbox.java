package org.feiqlight.android;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.feiqlight.android.core.IncomingBatchState;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.SecureIdentity;

/** 与拒收结果一起提交，在服务 IO 队列内恢复。网络层的入队、超时和关闭都不等于对方确认。 */
final class RejectionOutbox {
    private static final int PAGE = 64;
    private final ChatService service;
    private final Map<String, Replay> online = new HashMap<>();
    private LanNode connection;
    private int transport;

    RejectionOutbox(ChatService service) { this.service = service; }

    static void create(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE pending_rejections(id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "device TEXT NOT NULL, fingerprint TEXT NOT NULL, packet INTEGER NOT NULL, "
                + "file INTEGER NOT NULL, expires INTEGER NOT NULL, UNIQUE(device,fingerprint,packet,file))");
    }

    static void forget(ChatStore store, String fingerprint) {
        store.getWritableDatabase().delete("pending_rejections", "fingerprint=?", new String[]{fingerprint});
    }

    private static boolean identifiable(LanNode.Peer peer) {
        return Protocol.normalizeDeviceId(peer.deviceId) != null && SecureIdentity.validFingerprint(peer.fingerprint);
    }

    static void record(SQLiteDatabase db, LanNode.Peer peer, long packet, Integer selected,
            IncomingBatchState.BatchOutcome batch, Set<String> writers) {
        if (!identifiable(peer) || batch.refusedCount == 0) return;
        // 写线程仍可能完成保存，等 finishRejection 的复核事务确定实际拒收范围。
        for (IncomingBatchState.ItemOutcome item : batch.items) {
            if ((selected == null || selected == item.id)
                    && writers.contains(ChatService.fileKey(peer.id(), packet, item.id, false))) return;
        }
        long expires = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(7);
        if (selected == null && batch.refusedCount == batch.items.size()) {
            db.delete("pending_rejections", "device=? AND fingerprint=? AND packet=?",
                    new String[]{peer.deviceId, peer.fingerprint, Long.toString(packet)});
            insert(db, peer, packet, -1, expires);
            return;
        }
        for (IncomingBatchState.ItemOutcome item : batch.items) {
            if ((selected == null || selected == item.id) && IncomingBatchState.REFUSED.equals(item.nextState)) {
                insert(db, peer, packet, item.id, expires);
            }
        }
    }

    private static void insert(SQLiteDatabase db, LanNode.Peer peer, long packet, int file, long expires) {
        db.execSQL("INSERT OR IGNORE INTO pending_rejections(device,fingerprint,packet,file,expires) VALUES(?,?,?,?,?)",
                new Object[]{peer.deviceId, peer.fingerprint, packet, file, expires});
    }

    void notifyRejection(LanNode.Peer peer, long packet) {
        if (!identifiable(peer)) {
            service.showError("已本地拒收，缺少设备信息，通知无法排队");
            return;
        }
        LanNode current = service.node;
        if (current == null || service.disconnecting || !current.networkAvailable()) {
            service.showError("已本地拒收，重连后自动同步");
            return;
        }
        if (!current.isPeerTrusted(peer)) {
            service.showError("已本地拒收，设备未配对，通知无法排队");
            return;
        }
        new Replay(current, peer).deliver(packet);
    }

    void peersChanged(LanNode current, Map<String, LanNode.Peer> peers) {
        int epoch = current == null ? 0 : current.transportEpoch();
        if (connection != current || transport != epoch) {
            online.clear();
            connection = current;
            transport = epoch;
            service.store.getWritableDatabase().delete("pending_rejections", "expires<=?",
                    new String[]{Long.toString(System.currentTimeMillis())});
        }
        if (current == null) return;
        online.entrySet().removeIf(entry -> {
            LanNode.Peer peer = peers.get(entry.getKey());
            return peer == null || !peer.online || !entry.getValue().peer.fingerprint.equals(peer.fingerprint)
                    || !current.isPeerTrusted(peer);
        });
        for (LanNode.Peer peer : peers.values()) {
            if (!peer.online || online.containsKey(peer.id()) || !current.isPeerTrusted(peer)) continue;
            Replay replay = new Replay(current, peer);
            online.put(peer.id(), replay);
            replay.deliver(null);
        }
    }

    private final class Replay {
        final LanNode current;
        final LanNode.Peer peer;
        long lastId;
        boolean more;

        Replay(LanNode current, LanNode.Peer target) {
            this.current = current;
            peer = new LanNode.Peer(target.endpoint, target.login, target.host, target.name, target.group);
            peer.conversationId = target.id();
            peer.deviceId = target.deviceId;
            peer.fingerprint = target.fingerprint;
        }

        void deliver(Long packet) {
            if (service.node != current || service.disconnecting || service.stopped || !current.isPeerTrusted(peer)) return;
            int limit = lastId == 0 ? PAGE : 1;
            String[] args = {peer.deviceId, peer.fingerprint, Long.toString(System.currentTimeMillis()),
                    Long.toString(packet == null ? lastId : packet)};
            String sql = "SELECT id,packet,file FROM pending_rejections WHERE device=? AND fingerprint=? AND expires>? AND "
                    + (packet == null ? "id>?" : "packet=?") + " ORDER BY id LIMIT " + limit;
            try (Cursor rows = service.store.getReadableDatabase().rawQuery(sql, args)) {
                more = packet == null && rows.getCount() == limit;
                while (rows.moveToNext()) {
                    long id = rows.getLong(0);
                    int file = rows.getInt(2);
                    current.reject(peer, rows.getLong(1), file < 0 ? null : file, () -> service.queue(() -> confirmed(id)));
                    lastId = id;
                }
            } catch (IOException error) {
                service.showError("已本地拒收，等待重连 · " + error.getMessage());
            }
        }

        void confirmed(long id) {
            service.store.getWritableDatabase().delete("pending_rejections", "id=?", new String[]{Long.toString(id)});
            // 每确认一条补一个空位，任意一条迟到都不会阻塞下一页。
            if (more && online.get(peer.id()) == this && transport == current.transportEpoch()) deliver(null);
        }
    }
}
