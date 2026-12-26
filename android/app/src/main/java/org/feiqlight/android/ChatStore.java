package org.feiqlight.android;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteStatement;
import org.feiqlight.android.core.IncomingBatchState;
import org.feiqlight.android.core.ReceiveRetry;
import org.feiqlight.android.core.SendRetry;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.SecureIdentity;
import org.feiqlight.android.core.TransferStage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 数据库只在 ChatService 的单线程队列使用，避免网络回调与界面写入乱序。 */
final class ChatStore extends SQLiteOpenHelper {
    Runnable historyChanged=()->{};
    static final class Conversation {
        LanNode.Peer peer;
        String preview;
        long time;
        int unread;
        String note="";
        boolean pinned, hidden;
        long number;
        boolean duplicateName;
        String baseDisplayName() { return displayBase(peer.name,note); }
        String nameSuffix() { return duplicateName?" · #"+number:""; }
        String displayName() { return baseDisplayName()+nameSuffix(); }
    }
    private static String displayBase(String name,String note) {return note==null||note.trim().isEmpty()?(name==null?"":name):note;}
    final FileTaskIndex taskIndex = new FileTaskIndex(this);
    ChatStore(Context context) { super(context,"chat.db",null,16); }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE peers (id TEXT PRIMARY KEY, endpoint TEXT, login TEXT, host TEXT, name TEXT, grp TEXT, preview TEXT DEFAULT '', time INTEGER DEFAULT 0, unread INTEGER DEFAULT 0, utf8 INTEGER DEFAULT 0, note TEXT DEFAULT '', pinned INTEGER DEFAULT 0, hidden INTEGER DEFAULT 0, conversation_number INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE messages (id INTEGER PRIMARY KEY, peer TEXT, packet INTEGER, outgoing INTEGER, time INTEGER, text TEXT, state TEXT, files TEXT, local_files TEXT DEFAULT '[]', UNIQUE(peer,packet,outgoing))");
        db.execSQL("CREATE INDEX messages_peer_time ON messages(peer,time)");
        db.execSQL("ALTER TABLE peers ADD COLUMN device_id TEXT");
        db.execSQL("ALTER TABLE peers ADD COLUMN avatar TEXT");
        db.execSQL("ALTER TABLE peers ADD COLUMN fingerprint TEXT");
        db.execSQL("CREATE TABLE deleted_messages(peer TEXT NOT NULL, packet INTEGER NOT NULL, outgoing INTEGER NOT NULL, PRIMARY KEY(peer,packet,outgoing))");
        createTransfers(db);
        createReplies(db);
        createCancellations(db);
        createDeletedAttachments(db);
        db.execSQL("ALTER TABLE messages ADD COLUMN text_recipient TEXT");
        FileTaskIndex.create(db);
        createSendRetry(db);
        RejectionOutbox.create(db);
        RejectionOutbox.createReview(db);
        SendPreparationDrafts.create(db);
    }
    @Override public void onUpgrade(SQLiteDatabase db,int oldVersion,int newVersion) {
        if(oldVersion<2) db.execSQL("ALTER TABLE peers ADD COLUMN utf8 INTEGER DEFAULT 0");
        if(oldVersion<3) db.execSQL("ALTER TABLE messages ADD COLUMN local_files TEXT DEFAULT '[]'");
        if(oldVersion<4) { db.execSQL("ALTER TABLE peers ADD COLUMN note TEXT DEFAULT ''"); db.execSQL("ALTER TABLE peers ADD COLUMN pinned INTEGER DEFAULT 0"); db.execSQL("ALTER TABLE peers ADD COLUMN hidden INTEGER DEFAULT 0"); }
        // 只补本地显示编号，不改联系人主键、消息归属或原有备注。
        if(oldVersion<5) { db.execSQL("ALTER TABLE peers ADD COLUMN conversation_number INTEGER NOT NULL DEFAULT 0"); db.execSQL("UPDATE peers SET conversation_number=rowid"); }
        if(oldVersion<6) db.execSQL("ALTER TABLE peers ADD COLUMN device_id TEXT");
        if(oldVersion<7 && newVersion>=7) db.execSQL("ALTER TABLE peers ADD COLUMN avatar TEXT");
        if(oldVersion<8 && newVersion>=8) db.execSQL("ALTER TABLE peers ADD COLUMN fingerprint TEXT");
        if(oldVersion<9 && newVersion>=9)createTransfers(db);
        if(oldVersion<10&&newVersion>=10){createReplies(db);createCancellations(db);}
        if(oldVersion<11&&newVersion>=11)createDeletedAttachments(db);
        if (oldVersion < 12 && newVersion >= 12) db.execSQL("ALTER TABLE messages ADD COLUMN text_recipient TEXT");
        if(oldVersion<7 && newVersion>=7) db.execSQL("CREATE TABLE deleted_messages(peer TEXT NOT NULL, packet INTEGER NOT NULL, outgoing INTEGER NOT NULL, PRIMARY KEY(peer,packet,outgoing))");
        if (oldVersion < 13 && newVersion >= 13) {
            FileTaskIndex.create(db);
            createSendRetry(db);
        }
        if (oldVersion < 14 && newVersion >= 14) RejectionOutbox.create(db);
        if (oldVersion < 15 && newVersion >= 15) RejectionOutbox.createReview(db);
        if (oldVersion < 16 && newVersion >= 16) SendPreparationDrafts.create(db);
    }
    private static void createSendRetry(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE messages ADD COLUMN send_retry INTEGER NOT NULL DEFAULT 0");
        List<String> labels = new ArrayList<>();
        try (Cursor rows = db.rawQuery("SELECT DISTINCT state FROM messages WHERE outgoing=1", null)) {
            while (rows.moveToNext()) labels.add(rows.getString(0));
        }
        for (String label : labels) {
            SendRetry policy = SendRetry.legacy(label);
            if (policy != SendRetry.STOPPED) db.execSQL("UPDATE messages SET send_retry=? WHERE outgoing=1 AND state=?",
                    new Object[]{policy.code, label});
        }
        db.execSQL("CREATE INDEX messages_send_retry ON messages(peer,send_retry,time,id) WHERE outgoing=1");
    }
    private static void createTransfers(SQLiteDatabase db){db.execSQL("CREATE TABLE transfer_states(task TEXT PRIMARY KEY, peer TEXT NOT NULL, packet INTEGER NOT NULL, percent INTEGER NOT NULL, state TEXT NOT NULL, time INTEGER NOT NULL)");}
    private static void createDeletedAttachments(SQLiteDatabase db){db.execSQL("CREATE TABLE deleted_attachments(peer TEXT NOT NULL, packet INTEGER NOT NULL, outgoing INTEGER NOT NULL, file_id INTEGER NOT NULL, PRIMARY KEY(peer,packet,outgoing,file_id))");}
    private static void createCancellations(SQLiteDatabase db){db.execSQL("CREATE TABLE incoming_cancellations(id INTEGER PRIMARY KEY AUTOINCREMENT, token TEXT NOT NULL UNIQUE)");}
    void incomingCancellation(String key) {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try{db.execSQL("INSERT OR IGNORE INTO incoming_cancellations(token) VALUES(?)",new Object[]{key});
            db.execSQL("DELETE FROM incoming_cancellations WHERE id NOT IN (SELECT id FROM incoming_cancellations ORDER BY id DESC LIMIT 2048)");db.setTransactionSuccessful();}
        finally{db.endTransaction();}
    }
    List<String> incomingCancellations(){
        List<String> result=new ArrayList<>();
        try(Cursor cursor=getReadableDatabase().rawQuery("SELECT token FROM incoming_cancellations ORDER BY id",null)){while(cursor.moveToNext())result.add(cursor.getString(0));}
        return result;
    }
    Set<String> incomingCancellationSet() {
        return new HashSet<>(incomingCancellations());
    }
    boolean hasIncomingCancellation(String peer, long packet, int fileId) {
        String batch = peer + ":" + packet;
        String item = batch + ":" + fileId;
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT 1 FROM incoming_cancellations WHERE token=? OR token=? LIMIT 1",
                new String[]{batch, item})) {
            return cursor.moveToFirst();
        }
    }
    private static int fileIdFromTaskKey(String key) {
        int end = key.lastIndexOf('/');
        int start = end <= 0 ? -1 : key.lastIndexOf('/', end - 1);
        if (start < 0) return -1;
        try { return Integer.parseInt(key.substring(start + 1, end)); }
        catch (NumberFormatException ignored) { return -1; }
    }
    private static void createReplies(SQLiteDatabase db){db.execSQL("ALTER TABLE messages ADD COLUMN reply_packet INTEGER DEFAULT 0");db.execSQL("ALTER TABLE messages ADD COLUMN reply_outgoing INTEGER DEFAULT 0");db.execSQL("ALTER TABLE messages ADD COLUMN reply_sender TEXT");db.execSQL("ALTER TABLE messages ADD COLUMN reply_preview TEXT");}
    static final class TransferState {
        final String key, state;
        final int percent;
        final boolean derived;
        final ReceiveRetry retryPolicy;

        TransferState(String key, int percent, String state) { this(key, percent, state, false); }
        private TransferState(String key, int percent, String state, boolean derived) {
            this(key, percent, state, derived, ReceiveRetry.legacy(state));
        }
        TransferState(String key, int percent, String state, boolean derived, ReceiveRetry retryPolicy) {
            this.key = key;
            this.percent = percent;
            this.state = state;
            this.derived = derived;
            this.retryPolicy = retryPolicy;
        }
        ChatService.FileProgress snapshot() { return new ChatService.FileProgress(percent, state, 0, null, false, retryPolicy); }
    }
    boolean transfer(String key, String peer, long packet, int percent, String state) {
        return transfer(key, peer, packet, percent, state, false);
    }
    boolean commitReceivedFileDeletion(String key, String peer, long packet) {
        // 单条条件写入由 SQLite 自动提交。延迟约束失败也会回滚，下一次删除可沿用同一连接。
        return writeTransfer(getWritableDatabase(), key, peer, packet, 0, IncomingBatchState.DELETED, false, ReceiveRetry.STOPPED);
    }
    boolean transfer(String key, String peer, long packet, int percent, String state, boolean redownload) {
        return transfer(key, peer, packet, percent, state, redownload, ReceiveRetry.legacy(state));
    }
    boolean transfer(String key, String peer, long packet, int percent, String state, boolean redownload, ReceiveRetry policy) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransactionNonExclusive();
        try {
            boolean written = writeTransfer(db, key, peer, packet, percent, state, redownload, policy);
            db.setTransactionSuccessful();
            return written;
        } finally { db.endTransaction(); }
    }
    private boolean writeTransfer(
            SQLiteDatabase db, String key, String peer, long packet, int percent, String state, boolean redownload, ReceiveRetry policy) {
        boolean outgoing = key.endsWith("/true");
        String prior = null;
        try (Cursor cursor = db.rawQuery("SELECT state FROM transfer_states WHERE task=?", new String[]{key})) {
            if (cursor.moveToFirst()) prior = cursor.getString(0);
        }
        if (!IncomingOfferCompletion.canTransitionTransfer(outgoing, prior, state)) return false;
        if (!outgoing && !redownload && IncomingOfferCompletion.wasStored(prior)
                && !IncomingOfferCompletion.wasStored(state)) return false;
        int fileId = fileIdFromTaskKey(key);
        if (!outgoing && !"已导入记录".equals(state) && !IncomingOfferCompletion.ended(prior)
                && !IncomingOfferCompletion.canTransitionTransfer(false, IncomingOfferCompletion.CANCELED, state)
                && fileId >= 0 && hasIncomingCancellation(peer, packet, fileId)) return false;
        int dir = outgoing ? 1 : 0;
        String sql = "INSERT OR REPLACE INTO transfer_states(task,peer,packet,percent,state,time,retry_code)"
                + " SELECT ?1,?2,?3,?4,?5,?6,?10"
                + " WHERE (SELECT state FROM transfer_states WHERE task=?1) IS ?9"
                + " AND NOT EXISTS (SELECT 1 FROM deleted_messages WHERE peer=?2 AND packet=?3 AND outgoing=?7)"
                + " AND NOT EXISTS (SELECT 1 FROM deleted_attachments"
                + " WHERE peer=?2 AND packet=?3 AND outgoing=?7 AND file_id=?8)"
                + " AND (?5='已导入记录' OR NOT EXISTS (SELECT 1 FROM messages"
                + " WHERE peer=?2 AND packet=?3 AND outgoing=?7 AND state='已导入记录'))";
        try (SQLiteStatement insert = db.compileStatement(sql)) {
            Object[] parameters = {key, peer, packet, percent, state, System.currentTimeMillis(), dir, fileId, prior,
                    outgoing ? ReceiveRetry.STOPPED.code : policy.code};
            for (int i = 0; i < parameters.length; i++) DatabaseUtils.bindObjectToProgram(insert, i + 1, parameters[i]);
            return insert.executeInsert() != -1;
        }
    }
    List<TransferState> transfers(){return transfers(null,0);}
    List<TransferState> transfers(String peer,int limit){
        String sql = "SELECT task,percent,state,retry_code FROM transfer_states" + (peer == null ? "" : " WHERE peer=?")
                + " ORDER BY time DESC" + (limit > 0 ? " LIMIT " + limit : "");
        List<TransferState> result=new ArrayList<>();try(Cursor cursor=getReadableDatabase().rawQuery(sql,peer==null?null:new String[]{peer})){
            while (cursor.moveToNext()) result.add(restoredTransfer(cursor.getString(0), cursor.getInt(1),
                    cursor.getString(2), cursor.getInt(3)));
        }java.util.Collections.reverse(result);return result;
    }
    TransferState transfer(String key){
        try (Cursor cursor = getReadableDatabase().rawQuery("SELECT percent,state,retry_code FROM transfer_states WHERE task=?",
                new String[]{key})) {
            return cursor.moveToFirst()?restoredTransfer(key,cursor.getInt(0),cursor.getString(1),cursor.getInt(2)):null;
        }
    }
    Map<String, TransferState> transfersByKeys(Collection<String> keys) {
        Map<String, TransferState> result = new HashMap<>();
        if (keys == null || keys.isEmpty()) return result;
        List<String> unique = new ArrayList<>(new HashSet<>(keys));
        SQLiteDatabase db = getReadableDatabase();
        for (int offset = 0; offset < unique.size(); offset += 400) {
            int end = Math.min(unique.size(), offset + 400);
            int count = end - offset;
            String placeholders = String.join(",", Collections.nCopies(count, "?"));
            String[] args = unique.subList(offset, end).toArray(new String[0]);
            try (Cursor cursor = db.rawQuery(
                    "SELECT task,percent,state,retry_code FROM transfer_states WHERE task IN (" + placeholders + ")", args)) {
                while (cursor.moveToNext()) {
                    String task = cursor.getString(0);
                    result.put(task, restoredTransfer(task, cursor.getInt(1), cursor.getString(2), cursor.getInt(3)));
                }
            }
        }
        return result;
    }
    TransferState authoritativeTransfer(
            String peer, long packet, int fileId, boolean outgoing, String messageState) {
        String key = ChatService.fileKey(peer, packet, fileId, outgoing);
        TransferState saved = transfer(key);
        boolean canceled = !outgoing && hasIncomingCancellation(peer, packet, fileId);
        return mergeTransferState(key, outgoing, saved, canceled, messageState);
    }
    TransferState incomingFile(String peer, long packet, int fileId) {
        LanNode.Message message = findMessage(peer, packet, false);
        if (message == null || message.files.stream().noneMatch(file -> file.id == fileId)) return null;
        TransferState state = authoritativeTransfer(peer, packet, fileId, false, message.state);
        return state != null ? state : new TransferState(ChatService.fileKey(peer, packet, fileId, false), 0, "等待接收");
    }
    Map<String, TransferState> resolveMessageTransfers(String peer, List<LanNode.Message> rows) {
        List<String> keys = new ArrayList<>();
        boolean hasIncoming = false;
        for (LanNode.Message message : rows) {
            if (!message.outgoing && !message.files.isEmpty()) hasIncoming = true;
            for (Protocol.Attachment file : message.files) {
                keys.add(ChatService.fileKey(peer, message.number, file.id, message.outgoing));
            }
        }
        if (keys.isEmpty()) return Collections.emptyMap();
        Map<String, TransferState> stored = transfersByKeys(keys);
        Set<String> canceled = hasIncoming ? incomingCancellationSet() : Collections.emptySet();
        Map<String, TransferState> resolved = new HashMap<>(stored.size());
        for (LanNode.Message message : rows) {
            for (Protocol.Attachment file : message.files) {
                String key = ChatService.fileKey(peer, message.number, file.id, message.outgoing);
                boolean hit = !message.outgoing && isCanceledKey(canceled, peer, message.number, file.id);
                TransferState state = mergeTransferState(
                        key, message.outgoing, stored.get(key), hit, message.state);
                if (state != null) resolved.put(key, state);
            }
        }
        return resolved;
    }
    static boolean isCanceledKey(Set<String> canceled, String peer, long packet, int fileId) {
        if (canceled.isEmpty()) return false;
        String batch = peer + ":" + packet;
        return canceled.contains(batch) || canceled.contains(batch + ":" + fileId);
    }
    static TransferState mergeTransferState(
            String key,
            boolean outgoing,
            TransferState saved,
            boolean canceled,
            String messageState) {
        String state;
        if ("已导入记录".equals(messageState)) state = messageState;
        else if (outgoing) {
            if (!"已取消发送".equals(messageState) || saved != null && IncomingOfferCompletion.outgoingTerminal(saved.state)) {
                return saved;
            }
            state = messageState;
        } else {
            state = IncomingOfferCompletion.resolveIncomingState(saved, canceled, messageState);
        }
        if (state == null) return null;
        if (saved != null && state.equals(saved.state)) return saved;
        return new TransferState(key, "已保存".equals(state) ? 100 : 0, state, true);
    }
    private static TransferState restoredTransfer(String key,int percent,String state,int code){
        ReceiveRetry policy = ReceiveRetry.persisted(code, state);
        if(TransferStage.AWAITING_SAVE.equals(state))state="上次发送完毕，保存未确认";
        else if(state.startsWith("发送中"))state="上次退出，等待对方续传";
        else if (!key.endsWith("/true") && policy == ReceiveRetry.ACTIVE) {
            policy = ReceiveRetry.INTERRUPTED;
            state = "上次退出 · 点击续传";
        }
        return new TransferState(key,percent,state,false,policy);
    }
    void peer(LanNode.Peer p) {
        ContentValues v=new ContentValues(); v.put("id",p.id()); v.put("endpoint",p.endpoint.getAddress().getHostAddress()+":"+p.endpoint.getPort());
        v.put("login",p.login); v.put("host",p.host); v.put("name",p.name); v.put("grp",p.group); v.put("utf8",p.utf8?1:0);
        v.put("device_id",p.deviceId);
        if(p.avatar!=null) v.put("avatar",Protocol.normalizeAvatar(p.avatar));
        if(p.fingerprint!=null) v.put("fingerprint",p.fingerprint);
        SQLiteDatabase db=getWritableDatabase(); if (db.update("peers",v,"id=?",new String[]{p.id()})==0) {
            v.put("conversation_number",DatabaseUtils.longForQuery(db,"SELECT COALESCE(MAX(conversation_number),0)+1 FROM peers",null));db.insertOrThrow("peers",null,v);
        }
    }
    void peers(List<LanNode.Peer> peers) {
        // 一批发现只提交一次事务，避免联系人数量放大磁盘同步延迟。
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {for(LanNode.Peer peer:peers)peer(peer);db.setTransactionSuccessful();}finally{db.endTransaction();}
    }
    boolean message(LanNode.Peer p,LanNode.Message m,boolean update,boolean visible) {
        return message(p, m, update, visible, null);
    }
    boolean message(LanNode.Peer p, LanNode.Message m, boolean update, boolean visible, Runnable beforeCommit) {
        SQLiteDatabase db=getWritableDatabase(); db.beginTransaction();
        boolean contentChanged=false,committed=false;
        try {
            filterDeletedAttachments(p.id(),m);
            peer(p); ContentValues v=new ContentValues(); v.put("peer",p.id()); v.put("packet",m.number); v.put("outgoing",m.outgoing?1:0);
            v.put("time",m.time); v.put("text",m.text); v.put("state",m.state); v.put("files",Protocol.files(m.files));
            v.put("local_files",new org.json.JSONArray(m.localPaths).toString());
            v.put("text_recipient", m.textRecipient);
            v.put("send_retry", m.outgoing ? SendRetry.of(m).code : SendRetry.STOPPED.code);
            v.put("reply_packet",m.replyPacket);v.put("reply_outgoing",m.replyOutgoing?1:0);v.put("reply_sender",m.replySender);v.put("reply_preview",m.replyPreview);
            // REPLACE 会删除旧行再分配 id，导致同毫秒消息在 ACK 后换序；原位更新保持排序稳定。
            String[] key={p.id(),Long.toString(m.number),m.outgoing?"1":"0"}; boolean inserted;
            if(DatabaseUtils.longForQuery(db,"SELECT COUNT(*) FROM deleted_messages WHERE peer=? AND packet=? AND outgoing=?",key)>0){db.setTransactionSuccessful();return false;}
            long rowId;
            boolean indexChanged;
            try(Cursor existing=db.rawQuery("SELECT id,state,time,text,files,reply_packet,reply_outgoing,"
                    + "reply_sender,reply_preview,send_retry "
                    + "FROM messages WHERE peer=? AND packet=? AND outgoing=? LIMIT 1",key)) {
                inserted=!existing.moveToFirst();
                rowId = inserted ? -1 : existing.getLong(0);
                indexChanged = inserted ? !m.files.isEmpty() : update && (!m.files.isEmpty() || !"".equals(existing.getString(4)))
                        && (existing.getLong(2) != m.time || !java.util.Objects.equals(existing.getString(1), m.state)
                        || !java.util.Objects.equals(existing.getString(4), v.getAsString("files")));
                contentChanged=inserted||update&&(existing.getLong(2)!=m.time||!java.util.Objects.equals(existing.getString(3),m.text)||!java.util.Objects.equals(existing.getString(4),Protocol.files(m.files))
                    ||existing.getLong(5)!=m.replyPacket||(existing.getInt(6)!=0)!=m.replyOutgoing||!java.util.Objects.equals(existing.getString(7),m.replySender)||!java.util.Objects.equals(existing.getString(8),m.replyPreview));
                // 网络线程传来的是状态快照；取消落库后，旧失败或 ACK 快照不能覆盖这个本机终态。
                if (!inserted && m.outgoing) {
                    String prior = existing.getString(1);
                    if ("已取消发送".equals(prior) || "原附件已改变，请作为新附件发送".equals(prior) || m.textRecipient != null &&
                            (LanNode.Message.STOPPED_TEXT.equals(prior) || "设备信任已撤销，已停止发送".equals(prior)
                                    || "已送达".equals(prior))) {
                        v.put("state", prior);
                        v.put("send_retry", existing.getInt(9));
                    }
                }
            }
            // 已清空的消息不能被迟到的 ACK / 文件状态回调复活。
            if(inserted && update) { db.setTransactionSuccessful(); return false; }
            if(inserted) rowId = db.insertOrThrow("messages",null,v);
            else if(update) db.update("messages",v,"peer=? AND packet=? AND outgoing=?",key);
            if (indexChanged && inserted)
                FileTaskIndex.insert(db, rowId, p.id(), m.number, m.outgoing, m.time, m.state, m.files, Collections.emptyMap());
            else if (indexChanged)
                FileTaskIndex.replace(db, rowId, p.id(), m.number, m.outgoing, m.time, v.getAsString("state"), m.files);
            // 网络去重表会过期；持久层也必须幂等，重复旧消息不能抬高未读或倒退最近预览。
            if (!update && inserted) {
                String preview=m.text.isEmpty() && !m.files.isEmpty()?"[文件] "+m.files.get(0).name:m.text;
                preview=MessageText.normalizeLineBreaks(preview).replace('\n',' ');
                db.execSQL("UPDATE peers SET preview=?, time=?, unread=unread+?, hidden=0 WHERE id=?",new Object[]{preview,m.time,(!m.outgoing&&!visible)?1:0,p.id()});
            }
            if (inserted && beforeCommit != null) beforeCommit.run();
            db.setTransactionSuccessful();committed=true;
            return inserted;
        } finally { db.endTransaction();if(committed&&contentChanged)historyChanged.run(); }
    }
    void recoverPending() {
        getWritableDatabase().execSQL("UPDATE messages SET state='上次退出，未确认送达',send_retry=? WHERE outgoing=1 AND send_retry=?",
                new Object[]{SendRetry.RETRYABLE.code, SendRetry.AWAITING_ACK.code});
    }
    private void filterDeletedAttachments(String peer,LanNode.Message message) {
        java.util.Set<Integer> removed=new java.util.HashSet<>();
        try(Cursor cursor=getReadableDatabase().rawQuery("SELECT file_id FROM deleted_attachments WHERE peer=? AND packet=? AND outgoing=?",new String[]{peer,Long.toString(message.number),message.outgoing?"1":"0"})) {
            while(cursor.moveToNext())removed.add(cursor.getInt(0));
        }
        for(int index=message.files.size()-1;index>=0;index--)if(removed.contains(message.files.get(index).id)) {
            message.files.remove(index);if(index<message.localPaths.size())message.localPaths.remove(index);
        }
    }
    void deleteAttachmentRecord(String peer,long packet,boolean outgoing,int fileId) {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {
            LanNode.Message message=findMessage(peer,packet,outgoing);
            if(message==null||message.files.stream().noneMatch(file->file.id==fileId)){db.setTransactionSuccessful();return;}
            db.execSQL("INSERT OR IGNORE INTO deleted_attachments(peer,packet,outgoing,file_id) VALUES(?,?,?,?)",new Object[]{peer,packet,outgoing?1:0,fileId});
            filterDeletedAttachments(peer,message);
            if(message.files.isEmpty()&&message.text.trim().isEmpty())deleteMessages(peer,java.util.Collections.singletonList(message));
            else {
                ContentValues values=new ContentValues();values.put("files",Protocol.files(message.files));values.put("local_files",new org.json.JSONArray(message.localPaths).toString());
                db.update("messages",values,"peer=? AND packet=? AND outgoing=?",new String[]{peer,Long.toString(packet),outgoing?"1":"0"});
                refreshFileIndex(db, peer, message);
                db.execSQL("UPDATE peers SET preview=? WHERE id=? AND (SELECT id FROM messages WHERE peer=? ORDER BY time DESC,id DESC LIMIT 1)=(SELECT id FROM messages WHERE peer=? AND packet=? AND outgoing=?)",new Object[]{MessageText.normalizeLineBreaks(replyPreview(message)).replace('\n',' '),peer,peer,peer,packet,outgoing?1:0});
            }
            db.delete("transfer_states","task=?",new String[]{ChatService.fileKey(peer,packet,fileId,outgoing)});db.setTransactionSuccessful();
        }finally{db.endTransaction();historyChanged.run();}
    }
    private static String replyPreview(LanNode.Message message){return message.text.isEmpty()&&!message.files.isEmpty()?"[文件] "+message.files.get(0).name:message.text;}
    private void refreshFileIndex(SQLiteDatabase db, String peer, LanNode.Message message) {
        long id = DatabaseUtils.longForQuery(db, "SELECT id FROM messages WHERE peer=? AND packet=? AND outgoing=?",
                new String[]{peer, Long.toString(message.number), message.outgoing ? "1" : "0"});
        FileTaskIndex.replace(db, id, peer, message.number, message.outgoing, message.time, message.state, message.files);
    }
    void updateIncomingOffer(String peer, LanNode.Message message) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues fields = new ContentValues();
        fields.put("state", message.state);
        fields.put("text", message.text);
        fields.put("files", Protocol.files(message.files));
        db.update("messages", fields, "peer=? AND packet=? AND outgoing=0",
                new String[]{peer, Long.toString(message.number)});
        refreshFileIndex(db, peer, message);
        db.execSQL("UPDATE peers SET preview=? WHERE id=? AND "
                + "(SELECT id FROM messages WHERE peer=? ORDER BY time DESC,id DESC LIMIT 1)="
                + "(SELECT id FROM messages WHERE peer=? AND packet=? AND outgoing=0)",
                new Object[]{MessageText.normalizeLineBreaks(replyPreview(message)).replace('\n', ' '),
                        peer, peer, peer, message.number});
    }
    void deleteMessages(String peer,List<LanNode.Message> selected) {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {
            for(LanNode.Message message:selected) {
                String[] key={peer,Long.toString(message.number),message.outgoing?"1":"0"};
                if(db.delete("messages","peer=? AND packet=? AND outgoing=?",key)>0) {
                    db.delete("transfer_states","peer=? AND packet=? AND task LIKE ?",new String[]{peer,Long.toString(message.number),"%/"+message.outgoing});
                    // 删除消息号与正文删除在同一事务里，重启后的重复包不能恢复记录。
                    db.execSQL("INSERT OR IGNORE INTO deleted_messages(peer,packet,outgoing) VALUES(?,?,?)",new Object[]{peer,message.number,message.outgoing?1:0});
                }
            }
            String preview="";long time=0;
            try(Cursor last=db.rawQuery("SELECT text,files,time FROM messages WHERE peer=? ORDER BY time DESC,id DESC LIMIT 1",new String[]{peer})) {
                if(last.moveToFirst()){preview=last.getString(0);time=last.getLong(2);List<Protocol.Attachment> files=Protocol.parseStoredFiles(last.getString(1));if(preview.isEmpty()&&!files.isEmpty())preview="[文件] "+files.get(0).name;}
            }
            db.execSQL("UPDATE peers SET preview=?,time=? WHERE id=?",new Object[]{MessageText.normalizeLineBreaks(preview).replace('\n',' '),time,peer});db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        if (!db.inTransaction()) historyChanged.run();
    }
    void read(String id) { getWritableDatabase().execSQL("UPDATE peers SET unread=0 WHERE id=?",new Object[]{id}); }
    void edit(String id,String note,boolean pinned) {
        ContentValues v=new ContentValues();v.put("note",note.trim());v.put("pinned",pinned?1:0);getWritableDatabase().update("peers",v,"id=?",new String[]{id});
        historyChanged.run();
    }
    void remove(String id,boolean clear,boolean hide) {
        SQLiteDatabase db=getWritableDatabase();db.beginTransaction();
        try {
            if(clear) {
                // 与正文清空在同一事务里留存消息身份，重启后旧包不能作为新消息重新出现。
                db.execSQL("INSERT OR IGNORE INTO deleted_messages(peer,packet,outgoing) SELECT peer,packet,outgoing FROM messages WHERE peer=?",new Object[]{id});
                db.delete("messages","peer=?",new String[]{id});db.delete("transfer_states","peer=?",new String[]{id});db.execSQL("UPDATE peers SET preview='',time=0 WHERE id=?",new Object[]{id});
            }
            db.execSQL("UPDATE peers SET hidden=?,unread=0 WHERE id=?",new Object[]{hide?1:0,id});db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        historyChanged.run();
    }
    List<Conversation> conversations() {
        return conversations(1000);
    }
    List<Conversation> backupConversations(){return conversations(0);}
    private List<Conversation> conversations(int limit) {
        List<Conversation> result=new ArrayList<>();
        try (Cursor c=getReadableDatabase().rawQuery("SELECT endpoint,login,host,name,grp,preview,time,unread,utf8,note,pinned,hidden,conversation_number,id,device_id,avatar,fingerprint FROM peers ORDER BY pinned DESC,time DESC,name"+(limit>0?" LIMIT "+limit:""),null)) {
            while (c.moveToNext()) try {
                Conversation item=new Conversation(); item.peer=new LanNode.Peer(LanNode.endpoint(c.getString(0)),c.getString(1),c.getString(2),c.getString(3),c.getString(4));
                item.peer.conversationId=c.getString(13);item.peer.deviceId=Protocol.normalizeDeviceId(c.getString(14));
                item.peer.avatar=Protocol.normalizeAvatar(c.getString(15));
                item.peer.fingerprint=c.getString(16)!=null&&c.getString(16).matches("[0-9a-f]{64}")?c.getString(16):null;
                item.preview=MessageText.normalizeLineBreaks(c.getString(5)).replace('\n',' '); item.time=c.getLong(6); item.unread=c.getInt(7); item.peer.utf8=c.getInt(8)!=0; item.note=c.getString(9);item.pinned=c.getInt(10)!=0;item.hidden=c.getInt(11)!=0;item.number=c.getLong(12);result.add(item);
            } catch (IOException ignored) { }
        }
        // 重名判断不能被列表的 1000 条上限截断，否则旧会话进出窗口会让编号反复消失。
        Map<String,Integer> counts=new HashMap<>();
        try(Cursor c=getReadableDatabase().rawQuery("SELECT name,note FROM peers",null)) {
            while(c.moveToNext()) {String name=displayBase(c.getString(0),c.getString(1)).trim().toLowerCase(Locale.ROOT);counts.put(name,counts.getOrDefault(name,0)+1);}
        }
        for(Conversation item:result)item.duplicateName=counts.get(item.baseDisplayName().trim().toLowerCase(Locale.ROOT))>1;
        return result;
    }
    static final String MESSAGE_COLUMNS = "packet,outgoing,time,text,state,files,local_files,id,"
            + "reply_packet,reply_outgoing,reply_sender,reply_preview,text_recipient,send_retry";
    static final int HISTORY_PAGE_SIZE=100;
    static final class HistoryIndex {
        final long lastId,sourceCount;
        long total;
        final List<long[]> matches=new ArrayList<>();
        HistoryIndex(long lastId,long sourceCount){this.lastId=lastId;this.sourceCount=sourceCount;}
        int pageCount(){return total==0?0:(int)((total-1)/HISTORY_PAGE_SIZE+1);}
    }
    static final class HistoryPage {
        final HistoryIndex index;
        final int number;
        final List<LanNode.Message> rows=new ArrayList<>();
        HistoryPage(HistoryIndex index,int number){this.index=index;this.number=number;}
    }
    static LanNode.Message messageAt(Cursor cursor) {
        LanNode.Message message=new LanNode.Message();
        message.number=cursor.getLong(0);message.outgoing=cursor.getInt(1)!=0;message.time=cursor.getLong(2);
        message.text=cursor.getString(3);message.state=cursor.getString(4);message.files=Protocol.parseStoredFiles(cursor.getString(5));
        message.replyPacket=cursor.getLong(8);message.replyOutgoing=cursor.getInt(9)!=0;message.replySender=cursor.getString(10);message.replyPreview=cursor.getString(11);
        message.textRecipient = cursor.getString(12);
        SendRetry.persisted(cursor.getInt(13), message.state).set(message, message.state);
        if(message.outgoing && !cursor.isNull(6))try {
            org.json.JSONArray paths=new org.json.JSONArray(cursor.getString(6));
            for(int index=0;index<paths.length();index++)message.localPaths.add(paths.getString(index));
        } catch(org.json.JSONException ignored){message.localPaths.clear();}
        return message;
    }
    List<LanNode.Message> history(String peer) {
        List<LanNode.Message> rows=new ArrayList<>();
        try(Cursor cursor=getReadableDatabase().rawQuery("SELECT "+MESSAGE_COLUMNS+" FROM messages WHERE peer=? ORDER BY time DESC,id DESC LIMIT 200",new String[]{peer})) {
            while(cursor.moveToNext())rows.add(messageAt(cursor));
        }
        java.util.Collections.reverse(rows);return rows;
    }
    static final class FileTask {
        final String peer;final LanNode.Message message;final Protocol.Attachment file;
        java.io.File guestFile;
        android.net.Uri openUri;
        boolean stored,unavailable;
        // 保存完成会发布新进度对象。后续实物复核仍可确认同一份文件已从系统中删除。
        ChatService.FileProgress checkedSave;
        boolean savedSinceCheck(ChatService.FileProgress progress) {
            return progress != null && progress != checkedSave && progress.openUri != null && "已保存".equals(progress.state);
        }
        ReceivedStorage.SourceState sourceState;
        TransferState savedProgress;
        long messageId = -1;
        int ordinal;
        FileTask(String peer,LanNode.Message message,Protocol.Attachment file){this.peer=peer;this.message=message;this.file=file;}
        ReceiveRetry retryPolicy() { return savedProgress == null ? ReceiveRetry.INVITATION : savedProgress.retryPolicy; }
    }
    List<FileTask> fileTasks() {
        return taskIndex.page(null, null, -1);
    }
    LanNode.Message findMessage(String peer,long packet,boolean outgoing) {
        try(Cursor cursor=getReadableDatabase().rawQuery("SELECT "+MESSAGE_COLUMNS+" FROM messages WHERE peer=? AND packet=? AND outgoing=?",new String[]{peer,Long.toString(packet),outgoing?"1":"0"})) {
            return cursor.moveToFirst()?messageAt(cursor):null;
        }
    }
    List<LanNode.Message> selectedIncoming(String peer, List<LanNode.Message> selected) {
        List<String> packets = new ArrayList<>();
        for (LanNode.Message message : selected) {
            if (!message.outgoing) packets.add(Long.toString(message.number));
        }
        List<LanNode.Message> result = new ArrayList<>();
        for (int start = 0; start < packets.size(); start += 400) {
            List<String> args = new ArrayList<>(packets.subList(start, Math.min(start + 400, packets.size())));
            String slots = String.join(",", Collections.nCopies(args.size(), "?"));
            args.add(peer);
            String sql = "SELECT " + MESSAGE_COLUMNS + " FROM messages WHERE outgoing=0 AND packet IN (" + slots + ") AND peer=?";
            try (Cursor rows = getReadableDatabase().rawQuery(sql, args.toArray(new String[0]))) {
                while (rows.moveToNext()) result.add(messageAt(rows));
            }
        }
        return result;
    }
    LanNode.Peer findPeer(String id) throws IOException {
        try(Cursor cursor=getReadableDatabase().rawQuery("SELECT endpoint,login,host,name,grp,device_id,fingerprint FROM peers WHERE id=?",new String[]{id})) {
            if(!cursor.moveToFirst())return null;
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint(cursor.getString(0)),cursor.getString(1),cursor.getString(2),cursor.getString(3),cursor.getString(4));
            peer.conversationId=id;peer.deviceId=Protocol.normalizeDeviceId(cursor.getString(5));
            peer.fingerprint=SecureIdentity.validFingerprint(cursor.getString(6))?cursor.getString(6):null;return peer;
        }
    }
    List<LanNode.Message> incomingAttachments(String peer) {
        List<LanNode.Message> rows=new ArrayList<>();
        // 清空时读取全部入站附件，历史页的 LIMIT 200 不适用于文件清理。
        try(Cursor cursor=getReadableDatabase().rawQuery("SELECT "+MESSAGE_COLUMNS+" FROM messages WHERE peer=? AND outgoing=0 AND files<>'' ORDER BY id",new String[]{peer})) {
            while(cursor.moveToNext()){LanNode.Message message=messageAt(cursor);if(!message.files.isEmpty())rows.add(message);}
        }
        return rows;
    }
    List<Long> unconfirmedOutgoingPackets(String peer) {
        List<Long> packets=new ArrayList<>();
        try(Cursor cursor=getReadableDatabase().rawQuery("SELECT packet FROM messages WHERE peer=? AND outgoing=1 AND (state='等待确认' OR state LIKE '%未确认%' OR state LIKE '%失败%')",new String[]{peer})) {
            while(cursor.moveToNext())packets.add(cursor.getLong(0));
        }
        return packets;
    }
    List<LanNode.Message> unconfirmedOutgoingMessages(String peer,int limit) {
        return unconfirmedOutgoingMessages(peer,limit,message->true);
    }
    List<LanNode.Message> unconfirmedOutgoingMessages(String peer,int limit,java.util.function.Predicate<LanNode.Message> eligible) {
        return unconfirmedOutgoingMessages(peer,limit,eligible,false);
    }
    static final class OutgoingCursor {
        final long time;
        final long rowId;

        OutgoingCursor(long time, long rowId) {
            this.time = time;
            this.rowId = rowId;
        }

        int compareTo(long otherTime, long otherRowId) {
            int cmp = Long.compare(time, otherTime);
            return cmp != 0 ? cmp : Long.compare(rowId, otherRowId);
        }
    }

    static final class OutgoingCandidate {
        final long rowId;
        final LanNode.Message message;

        OutgoingCandidate(long rowId, LanNode.Message message) {
            this.rowId = rowId;
            this.message = message;
        }
    }

    List<LanNode.Message> allMessagesForPeer(String peer) {
        List<LanNode.Message> rows = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT " + MESSAGE_COLUMNS + " FROM messages WHERE peer=? ORDER BY time,id",
                new String[]{peer})) {
            while (cursor.moveToNext()) rows.add(messageAt(cursor));
        }
        return rows;
    }

    List<OutgoingCandidate> unconfirmedOutgoingPage(
            String peer, OutgoingCursor after, int limit, boolean recoverLegacyIdentityFailure) {
        if (limit < 1) throw new IllegalArgumentException("limit");
        List<OutgoingCandidate> messages = new ArrayList<>();
        String codes = Integer.toString(SendRetry.RETRYABLE.code);
        if (recoverLegacyIdentityFailure) codes += "," + SendRetry.LEGACY_IDENTITY.code;
        List<String> args = new ArrayList<>();
        args.add(peer);
        String sql = "SELECT " + MESSAGE_COLUMNS + " FROM messages WHERE peer=? AND outgoing=1 AND send_retry IN ("
                + codes + ")";
        if (after != null) {
            sql += " AND (time>? OR (time=? AND id>?))";
            String t = Long.toString(after.time);
            args.add(t);
            args.add(t);
            args.add(Long.toString(after.rowId));
        }
        sql += " ORDER BY time,id LIMIT ?";
        args.add(Integer.toString(limit));
        try (Cursor cursor = getReadableDatabase().rawQuery(sql, args.toArray(new String[0]))) {
            while (cursor.moveToNext()) {
                messages.add(new OutgoingCandidate(cursor.getLong(7), messageAt(cursor)));
            }
        }
        return messages;
    }

    List<LanNode.Message> unconfirmedOutgoingMessages(String peer,int limit,java.util.function.Predicate<LanNode.Message> eligible,boolean recoverLegacyIdentityFailure) {
        List<LanNode.Message> messages=new ArrayList<>();
        // 额度约束可执行任务，不能让已耗尽重试次数的旧记录占满首批并堵住后续消息。
        String codes = Integer.toString(SendRetry.RETRYABLE.code);
        if (recoverLegacyIdentityFailure) codes += "," + SendRetry.LEGACY_IDENTITY.code;
        String sql = "SELECT " + MESSAGE_COLUMNS + " FROM messages WHERE peer=? AND outgoing=1 AND send_retry IN ("
                + codes + ") ORDER BY time,id";
        try (Cursor cursor = getReadableDatabase().rawQuery(sql, new String[]{peer})) {
            while(messages.size()<limit&&cursor.moveToNext()){
                LanNode.Message message=messageAt(cursor);if(eligible.test(message))messages.add(message);
            }
        }
        return messages;
    }
    void stopWaitingTexts(String peer, String state) {
        SendRetry policy = LanNode.Message.STOPPED_TEXT.equals(state) ? SendRetry.MANUAL : SendRetry.STOPPED;
        String sql = "UPDATE messages SET state=?,send_retry=" + policy.code
                + " WHERE outgoing=1 AND text_recipient IS NOT NULL AND send_retry IN ("
                + SendRetry.AWAITING_ACK.code + "," + SendRetry.RETRYABLE.code + ")";
        if (peer == null) getWritableDatabase().execSQL(sql, new Object[]{state});
        else getWritableDatabase().execSQL(sql + " AND peer=?", new Object[]{state, peer});
    }

    boolean changeTextState(String peer, long packet, String prior, String state) {
        return changeTextState(peer, packet, prior, state, SendRetry.legacy(state));
    }
    boolean changeTextState(String peer, long packet, String prior, String state, SendRetry policy) {
        ContentValues values = new ContentValues();
        values.put("state", state);
        values.put("send_retry", policy.code);
        return getWritableDatabase().update("messages", values, "peer=? AND packet=? AND outgoing=1 AND state=?",
                new String[]{peer, Long.toString(packet), prior}) == 1;
    }
    static final class OutgoingStopCommit {
        final boolean committed;
        final List<String> writtenKeys;

        OutgoingStopCommit(boolean committed, List<String> writtenKeys) {
            this.committed = committed;
            this.writtenKeys = writtenKeys;
        }
    }

    OutgoingStopCommit markRetrySourceChanged(String peer, LanNode.Message record, int[] changedFileIds) {
        if (changedFileIds == null || changedFileIds.length == 0) {
            return new OutgoingStopCommit(false, Collections.emptyList());
        }
        SQLiteDatabase db = getWritableDatabase();
        List<String> written = new ArrayList<>();
        db.beginTransactionNonExclusive();
        try {
            LanNode.Message latest = findMessage(peer, record.number, true);
            if (latest == null || !latest.canRetry()) return new OutgoingStopCommit(false, Collections.emptyList());
            boolean matchedAny = false;
            for (int fileId : changedFileIds) {
                if (latest.files.stream().noneMatch(file -> file.id == fileId)) continue;
                matchedAny = true;
                String key = ChatService.fileKey(peer, record.number, fileId, true);
                if (writeTransfer(db, key, peer, record.number, 0, "原附件已改变", false, ReceiveRetry.STOPPED)) {
                    written.add(key);
                }
            }
            if (!matchedAny) return new OutgoingStopCommit(false, Collections.emptyList());
            ContentValues values = new ContentValues();
            values.put("state", "原附件已改变，请作为新附件发送");
            values.put("send_retry", SendRetry.STOPPED.code);
            int updated = db.update("messages", values, "peer=? AND packet=? AND outgoing=1",
                    new String[]{peer, Long.toString(record.number)});
            if (updated != 1) return new OutgoingStopCommit(false, Collections.emptyList());
            db.setTransactionSuccessful();
            return new OutgoingStopCommit(true, written);
        } finally {
            db.endTransaction();
        }
    }

    OutgoingStopCommit stopOutgoingRetry(String peer, long packet) {
        SQLiteDatabase db = getWritableDatabase();
        List<String> written = new ArrayList<>();
        db.beginTransactionNonExclusive();
        try {
            LanNode.Message latest = findMessage(peer, packet, true);
            if (latest == null || !latest.canRetry() || latest.files.isEmpty()) {
                return new OutgoingStopCommit(false, Collections.emptyList());
            }
            for (Protocol.Attachment file : latest.files) {
                String key = ChatService.fileKey(peer, packet, file.id, true);
                if (writeTransfer(db, key, peer, packet, 0, "已取消发送", false, ReceiveRetry.STOPPED)) {
                    written.add(key);
                }
            }
            ContentValues values = new ContentValues();
            values.put("state", "已取消发送");
            values.put("send_retry", SendRetry.STOPPED.code);
            int updated = db.update("messages", values, "peer=? AND packet=? AND outgoing=1",
                    new String[]{peer, Long.toString(packet)});
            if (updated != 1) return new OutgoingStopCommit(false, Collections.emptyList());
            db.setTransactionSuccessful();
            return new OutgoingStopCommit(true, written);
        } finally {
            db.endTransaction();
        }
    }
    List<LanNode.Message> historyAround(String peer,LanNode.Message target) {
        SQLiteDatabase database=getReadableDatabase();long time,rowId;
        try(Cursor cursor=database.rawQuery("SELECT time,id FROM messages WHERE peer=? AND packet=? AND outgoing=?",new String[]{peer,Long.toString(target.number),target.outgoing?"1":"0"})) {
            if(!cursor.moveToFirst())return new ArrayList<>();
            time=cursor.getLong(0);rowId=cursor.getLong(1);
        }
        String[] key={peer,Long.toString(time),Long.toString(time),Long.toString(rowId)};
        List<LanNode.Message> rows=new ArrayList<>();
        String select="SELECT "+MESSAGE_COLUMNS+" FROM messages WHERE peer=? AND ";
        try(Cursor cursor=database.rawQuery(select+"(time<? OR (time=? AND id<=?)) ORDER BY time DESC,id DESC LIMIT 100",key)) {
            while(cursor.moveToNext())rows.add(messageAt(cursor));
        }
        java.util.Collections.reverse(rows);
        try(Cursor cursor=database.rawQuery(select+"(time>? OR (time=? AND id>?)) ORDER BY time,id LIMIT 100",key)) {
            while(cursor.moveToNext())rows.add(messageAt(cursor));
        }
        return rows;
    }
    HistoryPage search(String peer,String query,int wanted,HistoryIndex index,java.util.function.BooleanSupplier current) {
        return search(peer,query,wanted,index,current,0);
    }
    HistoryPage search(String peer,String query,int wanted,HistoryIndex index,java.util.function.BooleanSupplier current,int category) {
        SQLiteDatabase database=getReadableDatabase();
        long lastId=index==null?DatabaseUtils.longForQuery(database,"SELECT coalesce(max(id),0) FROM messages",null):index.lastId;
        String[] scope={peer,Long.toString(lastId)};
        long sourceCount=DatabaseUtils.longForQuery(database,"SELECT count(*) FROM messages WHERE peer=? AND id<=?",scope);
        if(index==null || index.sourceCount!=sourceCount) {
            index=new HistoryIndex(lastId,sourceCount);
            if(query.isEmpty()&&category==0)index.total=sourceCount;
            else {
                String sql="SELECT id,text,files FROM messages WHERE peer=? AND id<=? ORDER BY time DESC,id DESC";
                try(Cursor cursor=database.rawQuery(sql,scope)) {
                    while(current.getAsBoolean() && cursor.moveToNext()) {
                        List<Protocol.Attachment> files=Protocol.parseStoredFiles(cursor.getString(2));
                        if(!matchesCategory(cursor.getString(1),files,category)||!contains(cursor.getString(1),query)&&files.stream().noneMatch(file->contains(file.name,query)))continue;
                        int offset=(int)(index.total%HISTORY_PAGE_SIZE);
                        if(offset==0)index.matches.add(new long[HISTORY_PAGE_SIZE]);
                        index.matches.get(index.matches.size()-1)[offset]=cursor.getLong(0);
                        index.total++;
                    }
                }
            }
        }
        int number=Math.max(1,Math.min(wanted,index.pageCount()));
        HistoryPage page=new HistoryPage(index,number);
        if(!current.getAsBoolean() || index.total==0)return page;
        long start=(long)(number-1)*HISTORY_PAGE_SIZE;
        String select="SELECT "+MESSAGE_COLUMNS+" FROM messages WHERE peer=? AND ";
        String sql;
        List<String> arguments=new ArrayList<>();arguments.add(peer);
        if(query.isEmpty()&&category==0) {
            sql=select+"id<=? ORDER BY time DESC,id DESC LIMIT ? OFFSET ?";
            arguments.add(scope[1]);arguments.add(Integer.toString(HISTORY_PAGE_SIZE));arguments.add(Long.toString(start));
        } else {
            long[] ids=index.matches.get(number-1);
            int length=(int)Math.min(HISTORY_PAGE_SIZE,index.total-start);
            sql=select+"id IN ("+String.join(",",java.util.Collections.nCopies(length,"?"))+") ORDER BY time DESC,id DESC";
            for(int position=0;position<length;position++)arguments.add(Long.toString(ids[position]));
        }
        try(Cursor cursor=database.rawQuery(sql,arguments.toArray(new String[0]))) {
            while(current.getAsBoolean() && cursor.moveToNext())page.rows.add(messageAt(cursor));
        }
        java.util.Collections.reverse(page.rows);return page;
    }
    static boolean contains(String value,String query) {
        for(int index=0;index<=value.length()-query.length();index++)if(value.regionMatches(true,index,query,0,query.length()))return true;
        return false;
    }
    static boolean matchesCategory(String text,List<Protocol.Attachment> files,int category) {
        if(category==0)return true;
        if(category==1)return files.stream().anyMatch(file->MediaPreview.supported(file.name));
        if(category==2)return !files.isEmpty();
        return category==3&&!MessageLinks.find(text).isEmpty();
    }
    static final class GlobalMatch {
        final String peer;
        final LanNode.Message latest;
        int count;
        GlobalMatch(String peer,LanNode.Message latest){this.peer=peer;this.latest=latest;}
    }
    List<GlobalMatch> searchGlobal(String query,java.util.function.BooleanSupplier current) {
        Map<String,GlobalMatch> groups=new java.util.LinkedHashMap<>();
        if(query.isEmpty())return new ArrayList<>();
        String like="%"+query.replace("\\","\\\\").replace("%","\\%").replace("_","\\_")+"%";
        String sql="SELECT m."+MESSAGE_COLUMNS.replace(",",",m.")+",m.peer FROM messages m JOIN peers p ON p.id=m.peer "+
                "WHERE p.hidden=0 AND (m.text LIKE ? ESCAPE '\\' OR m.files LIKE ? ESCAPE '\\') ORDER BY m.time DESC,m.id DESC";
        try(Cursor cursor=getReadableDatabase().rawQuery(sql,new String[]{like,like})) {
            while(current.getAsBoolean()&&cursor.moveToNext()) {
                LanNode.Message message=messageAt(cursor);
                if(!contains(message.text,query)&&message.files.stream().noneMatch(file->contains(file.name,query)))continue;
                String peer = cursor.getString(cursor.getColumnIndexOrThrow("peer"));
                GlobalMatch group = groups.get(peer);
                if(group==null){if(groups.size()>=100)continue;group=new GlobalMatch(peer,message);groups.put(peer,group);}
                group.count++;
            }
        }
        return new ArrayList<>(groups.values());
    }
}
