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

    static void createReview(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE rejection_review(peer TEXT NOT NULL, device TEXT NOT NULL, fingerprint TEXT NOT NULL, "
                + "packet INTEGER NOT NULL, file INTEGER NOT NULL, expires INTEGER NOT NULL, PRIMARY KEY(peer,packet,file))");
    }

    static void forget(ChatStore store, String fingerprint) {
        SQLiteDatabase db = store.getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("rejection_review", "fingerprint=?", new String[]{fingerprint});
            db.delete("pending_rejections", "fingerprint=?", new String[]{fingerprint});
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }

    private static boolean identifiable(LanNode.Peer peer) {
        return Protocol.normalizeDeviceId(peer.deviceId) != null && SecureIdentity.validFingerprint(peer.fingerprint);
    }

    static void record(SQLiteDatabase db, LanNode.Peer peer, long packet, Integer selected,
            IncomingBatchState.BatchOutcome batch, Set<String> writers) {
        if (!identifiable(peer)) return;
        long expires = System.currentTimeMillis() + TimeUnit.DAYS.toMillis(7);
        boolean reviewing = false;
        // 写线程仍可能完成保存，等 finishRejection 的复核事务确定实际拒收范围。
        for (IncomingBatchState.ItemOutcome item : batch.items) {
            if (selected != null && selected != item.id) continue;
            if (writers.contains(ChatService.fileKey(peer.id(), packet, item.id, false))) reviewing = true;
        }
        for (IncomingBatchState.ItemOutcome item : batch.items) {
            if (selected != null && selected != item.id) continue;
            if (reviewing && IncomingBatchState.REFUSED.equals(item.nextState)) {
                db.execSQL("INSERT OR IGNORE INTO rejection_review(peer,device,fingerprint,packet,file,expires) VALUES(?,?,?,?,?,?)",
                        new Object[]{peer.id(), peer.deviceId, peer.fingerprint, packet, item.id, expires});
            } else {
                db.delete("rejection_review", "peer=? AND packet=? AND file=?",
                        new String[]{peer.id(), Long.toString(packet), Integer.toString(item.id)});
            }
        }
        if (reviewing || batch.refusedCount == 0) return;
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

    void recoverInterrupted() throws IOException {
        SQLiteDatabase db = service.store.getWritableDatabase();
        db.delete("rejection_review", "expires<=?", new String[]{Long.toString(System.currentTimeMillis())});
        java.util.List<Runnable> pending = new java.util.ArrayList<>();
        try (Cursor rows = db.rawQuery("SELECT peer,device,fingerprint,packet,file FROM rejection_review", null)) {
            while (rows.moveToNext()) {
                LanNode.Peer peer = service.store.findPeer(rows.getString(0));
                if (peer == null || !rows.getString(1).equals(peer.deviceId) || !rows.getString(2).equals(peer.fingerprint)) continue;
                long packet = rows.getLong(3);
                int file = rows.getInt(4);
                pending.add(() -> {
                    IncomingOfferCompletion.Committed result = IncomingOfferCompletion.commit(service, peer,
                            packet, IncomingBatchState.REFUSED, null, file, null);
                    if (result != null) result.run();
                });
            }
        }
        for (Runnable action : pending) action.run();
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
                    long epoch = service.connectionEpoch();
                    current.reject(peer, rows.getLong(1), file < 0 ? null : file,
                            () -> CommitPublish.commitBlocking(service, epoch,
                                    () -> service.store.getWritableDatabase().delete("pending_rejections", "id=?",
                                            new String[]{Long.toString(id)}),
                                    deleted -> refill()));
                    lastId = id;
                }
            } catch (IOException error) {
                service.showError("已本地拒收，等待重连 · " + error.getMessage());
            }
        }

        void refill() {
            // 每确认一条补一个空位，任意一条迟到都不会阻塞下一页。
            if (more && online.get(peer.id()) == this && transport == current.transportEpoch()) deliver(null);
        }
    }
}
