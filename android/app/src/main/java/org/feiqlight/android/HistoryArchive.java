package org.feiqlight.android;

import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.content.Context;
import android.util.JsonReader;
import android.util.JsonWriter;
import android.util.JsonToken;
import org.json.*;
import org.feiqlight.android.core.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class HistoryArchive {
    private static final int MAX_CONTACTS = 2000;

    private HistoryArchive(){}
    static void writeStream(ChatStore store,OutputStream output)throws IOException {
        List<ChatStore.Conversation> contacts = store.backupConversations();
        checkContactCount(contacts.size());
        JsonWriter writer=new JsonWriter(new OutputStreamWriter(output,StandardCharsets.UTF_8));
        writer.beginObject().name("format").value(1).name("contacts").beginArray();
        for (ChatStore.Conversation item : contacts) {
            LanNode.Peer peer = item.peer;
            checkContact(peer.id(), peer.name, item.note, peer.avatar);
            writer.beginObject();
            writer.name("id").value(peer.id()).name("name").value(peer.name).name("note").value(item.note).name("avatar").value(peer.avatar)
                .name("deviceId").value(peer.deviceId).name("endpoint").value(peer.endpoint.getAddress().getHostAddress()+":"+peer.endpoint.getPort())
                .name("login").value(peer.login).name("host").value(peer.host).name("group").value(peer.group).name("messages").beginArray();
            try(Cursor rows=store.getReadableDatabase().rawQuery("SELECT packet,outgoing,time,text,files,reply_packet,reply_outgoing,reply_sender,reply_preview FROM messages WHERE peer=? ORDER BY time,id",new String[]{peer.id()})) {
                while (rows.moveToNext()) {
                    long packet = rows.getLong(0), time = rows.getLong(2), reply = rows.getLong(5);
                    boolean outgoing = rows.getInt(1) != 0;
                    String text = rows.getString(3), sender = outgoing ? "我" : peer.name;
                    String replySender = rows.getString(7), preview = rows.getString(8);
                    List<Protocol.Attachment> files = Protocol.parseStoredFiles(rows.getString(4));
                    checkMessage(packet, time, text, sender, reply, replySender, preview, files.size());
                    writer.beginObject().name("packet").value(packet).name("outgoing").value(outgoing).name("time").value(time)
                            .name("text").value(text).name("sender").value(sender).name("files").beginArray();
                    for (Protocol.Attachment file : files) {
                        checkFile(file.id, file.name, file.size);
                        writer.beginObject().name("id").value(file.id).name("name").value(file.name)
                                .name("size").value(file.size).endObject();
                    }
                    writer.endArray().name("replyPacket").value(reply).name("replyOutgoing").value(rows.getInt(6) != 0)
                            .name("replySender").value(replySender).name("replyPreview").value(preview).endObject();
                }
            }
            writer.endArray().endObject();
        }
        writer.endArray().endObject();writer.flush();
    }
    static final class Backup implements Closeable {
        final File path;final SQLiteDatabase database;final JSONArray contacts=new JSONArray();
        Backup(Context context)throws IOException {
            path=File.createTempFile("history-import-",".db",context.getCacheDir());database=SQLiteDatabase.openOrCreateDatabase(path,null);
            database.execSQL("CREATE TABLE contacts (position INTEGER PRIMARY KEY,id TEXT UNIQUE,metadata TEXT,count INTEGER)");
            database.execSQL("CREATE TABLE entries (contact INTEGER,packet INTEGER,outgoing INTEGER,entry TEXT,PRIMARY KEY(contact,packet,outgoing))");
        }
        public void close(){database.close();SQLiteDatabase.deleteDatabase(path);}
    }
    static Backup readStream(Context context,InputStream encrypted)throws IOException {
        return readStream(context, encrypted, null);
    }
    static Backup readStream(Context context, InputStream encrypted, String password) throws IOException {
        if (encrypted == null) throw new IOException("无法打开备份文件");
        Backup backup = null;
        try (InputStream raw = encrypted) {
            backup = new Backup(context);
            try (InputStream plain = password == null ? HistoryCipher.decodeStream(raw)
                    : new ByteArrayInputStream(HistoryCipher.decode(HistoryCipher.read(raw), password))) {
                stage(backup, plain);
            }
            return backup;
        } catch (IOException | RuntimeException | Error error) {
            if (backup != null) backup.close();
            throw error;
        }
    }
    private static void stage(Backup backup, InputStream plain) throws IOException {
        backup.database.beginTransaction();
        try {
        try (JsonReader reader = new JsonReader(new InputStreamReader(plain, StandardCharsets.UTF_8))) {
            int format=0,index=0;boolean contactsRead=false;reader.beginObject();
            while(reader.hasNext()) {
                String name=reader.nextName();
                if(name.equals("format"))format=reader.nextInt();
                else if(name.equals("contacts")) {
                    if(contactsRead)throw new IOException("备份联系人字段重复");contactsRead=true;reader.beginArray();
                    while(reader.hasNext()) {
                        checkContactCount(index + 1);
                        JSONObject metadata = new JSONObject();
                        int count = 0;
                        boolean messagesRead = false;
                        reader.beginObject();
                        while(reader.hasNext()) {
                            String field=reader.nextName();
                            if(field.equals("messages")) {
                                if(messagesRead)throw new IOException("备份消息字段重复");messagesRead=true;reader.beginArray();
                                while(reader.hasNext()) {
                                    JSONObject entry=(JSONObject)readValue(reader,0);
                                    JSONObject single=new JSONObject().put("id","validation").put("messages",new JSONArray().put(entry));
                                    validate(new JSONObject().put("format",1).put("contacts",new JSONArray().put(single)));
                                    backup.database.execSQL("INSERT INTO entries VALUES(?,?,?,?)",new Object[]{index,entry.getLong("packet"),entry.getBoolean("outgoing")?1:0,entry.toString()});count++;
                                }
                                reader.endArray();
                            }else metadata.put(field,readValue(reader,0));
                        }
                        reader.endObject();if(!messagesRead)throw new IOException("备份缺少消息列表");metadata.put("messages",new JSONArray());
                        validate(new JSONObject().put("format",1).put("contacts",new JSONArray().put(metadata)));
                        backup.database.execSQL("INSERT INTO contacts VALUES(?,?,?,?)",new Object[]{index,metadata.getString("id"),metadata.toString(),count});
                        metadata.put("messageCount",count);backup.contacts.put(metadata);index++;
                    }
                    reader.endArray();
                }else throw new IOException("备份包含未知顶层字段");
            }
            reader.endObject();if(format!=1||!contactsRead||reader.peek()!=JsonToken.END_DOCUMENT)throw new IOException("备份格式无效");
        }
            backup.database.setTransactionSuccessful();
        }catch(JSONException|RuntimeException error){throw new IOException("备份内容无效，原记录未更改",error);}
        finally { backup.database.endTransaction(); }
    }
    private static Object readValue(JsonReader reader,int depth)throws IOException,JSONException {
        if(depth>8)throw new IOException("备份嵌套层级过深");
        switch(reader.peek()) {
            case BEGIN_OBJECT:
                JSONObject object=new JSONObject();reader.beginObject();int fields=0;
                while(reader.hasNext()){String key=reader.nextName();if(++fields>32||object.has(key))throw new IOException("备份字段无效或重复");object.put(key,readValue(reader,depth+1));}reader.endObject();return object;
            case BEGIN_ARRAY:
                JSONArray array=new JSONArray();reader.beginArray();while(reader.hasNext()){if(array.length()>=20)throw new IOException("备份附件超过限制");array.put(readValue(reader,depth+1));}reader.endArray();return array;
            case STRING:
                String text=reader.nextString();if(text.length()>MessageText.INPUT_LIMIT)throw new IOException("备份单字段过长");return text;
            case NUMBER:return reader.nextLong();
            case BOOLEAN:return reader.nextBoolean();
            case NULL:reader.nextNull();return JSONObject.NULL;
            default:throw new IOException("备份JSON字段无效");
        }
    }
    static int importSelected(ChatStore store,Backup backup,Set<String> selected)throws IOException {
        return importSelected(store,backup,selected,()->true);
    }
    static int importSelected(ChatStore store,Backup backup,Set<String> selected,java.util.function.BooleanSupplier active)throws IOException {
        SQLiteDatabase target=store.getWritableDatabase();target.beginTransaction();int added=0;boolean any=false;
        try(Cursor contacts=backup.database.rawQuery("SELECT position,metadata FROM contacts WHERE count>0 ORDER BY position",null)) {
            while(contacts.moveToNext()) {
                if(!active.getAsBoolean())throw new IOException("服务已停止，导入已取消");
                JSONObject contact=new JSONObject(contacts.getString(1));String id=contact.getString("id");if(!selected.contains(id))continue;any=true;
                LanNode.Peer peer=store.findPeer(id);
                if(peer==null){java.net.InetSocketAddress endpoint;try{endpoint=LanNode.endpoint(string(contact,"endpoint"));}catch(IOException|IllegalArgumentException invalid){endpoint=LanNode.endpoint("127.0.0.1:2425");}
                    peer=new LanNode.Peer(endpoint,string(contact,"login"),string(contact,"host"),string(contact,"name"),string(contact,"group"));peer.conversationId=id;peer.deviceId=Protocol.normalizeDeviceId(string(contact,"deviceId"));peer.avatar=Protocol.normalizeAvatar(string(contact,"avatar"));store.peer(peer);store.edit(id,string(contact,"note"),false);
                }
                try(Cursor entries=backup.database.rawQuery("SELECT entry FROM entries WHERE contact=? ORDER BY rowid",new String[]{Integer.toString(contacts.getInt(0))});
                    android.database.sqlite.SQLiteStatement insert=target.compileStatement("INSERT OR IGNORE INTO messages(peer,packet,outgoing,time,text,state,files,local_files,reply_packet,reply_outgoing,reply_sender,reply_preview) SELECT ?,?,?,?,?,'已导入记录',?,'[]',?,?,?,? WHERE NOT EXISTS(SELECT 1 FROM deleted_messages WHERE peer=? AND packet=? AND outgoing=?)")) {
                    while(entries.moveToNext()) {
                        if(!active.getAsBoolean())throw new IOException("服务已停止，导入已取消");
                        JSONObject entry=new JSONObject(entries.getString(0));long packet=entry.getLong("packet");boolean outgoing=entry.getBoolean("outgoing");List<Protocol.Attachment> files=new ArrayList<>();JSONArray attached=entry.getJSONArray("files");
                        for(int f=0;f<attached.length();f++){JSONObject file=attached.getJSONObject(f);files.add(new Protocol.Attachment(file.getInt("id"),file.getString("name"),file.getLong("size"),0));}
                        insert.clearBindings();insert.bindString(1,id);insert.bindLong(2,packet);insert.bindLong(3,outgoing?1:0);insert.bindLong(4,entry.getLong("time"));insert.bindString(5,entry.getString("text"));insert.bindString(6,Protocol.files(files));
                        insert.bindLong(7,entry.optLong("replyPacket"));insert.bindLong(8,entry.optBoolean("replyOutgoing")?1:0);insert.bindString(9,string(entry,"replySender"));insert.bindString(10,string(entry,"replyPreview"));insert.bindString(11,id);insert.bindLong(12,packet);insert.bindLong(13,outgoing?1:0);
                        long rowId = insert.executeInsert();
                        if (rowId < 0) continue;
                        FileTaskIndex.insert(target, rowId, id, packet, outgoing, entry.getLong("time"), "已导入记录", files,
                                java.util.Collections.emptyMap());
                        added++;
                        for(Protocol.Attachment file:files)store.transfer(ChatService.fileKey(id,packet,file.id,outgoing),id,packet,0,"已导入记录");
                    }
                }
                try(Cursor last=target.rawQuery("SELECT text,files,time FROM messages WHERE peer=? ORDER BY time DESC,id DESC LIMIT 1",new String[]{id})) {
                    if(last.moveToFirst()){String preview=last.getString(0);List<Protocol.Attachment> files=Protocol.parseStoredFiles(last.getString(1));if(preview.isEmpty()&&!files.isEmpty())preview="[文件] "+files.get(0).name;target.execSQL("UPDATE peers SET preview=?,time=? WHERE id=?",new Object[]{MessageText.normalizeLineBreaks(preview).replace('\n',' '),last.getLong(2),id});}
                }
            }
            if(!any)throw new IOException("所选联系人没有可导入的聊天记录");if(!active.getAsBoolean())throw new IOException("服务已停止，导入已取消");target.setTransactionSuccessful();return added;
        }catch(JSONException|RuntimeException error){throw new IOException("导入未完成，原记录已回滚",error);}
        finally{target.endTransaction();}
    }
    static String string(JSONObject object,String key){return object.isNull(key)?"":object.optString(key,"");}
    static JSONObject contact(ChatStore.Conversation item)throws JSONException {
        LanNode.Peer peer=item.peer;
        return new JSONObject().put("id",peer.id()).put("name",peer.name).put("note",item.note).put("avatar",peer.avatar).put("deviceId",peer.deviceId)
            .put("endpoint",peer.endpoint.getAddress().getHostAddress()+":"+peer.endpoint.getPort()).put("login",peer.login).put("host",peer.host).put("group",peer.group);
    }
    private static void checkContactCount(int count) throws IOException {
        if (count > MAX_CONTACTS) throw new IOException("单份备份最多 " + MAX_CONTACTS + " 个联系人，请分批手动导出");
    }

    private static void checkContact(String id, String name, String note, String avatar) throws IOException {
        if (id.isEmpty() || id.length() > 256 || id.indexOf(0) >= 0 || name != null && name.length() > 128
                || note != null && note.length() > 64 || avatar != null && avatar.length() > 256000) {
            throw new IOException("备份联系人信息无效或重复");
        }
    }

    private static void checkMessage(long packet, long time, String text, String sender, long reply,
            String replySender, String preview, int fileCount) throws IOException {
        if (packet <= 0 || time < 0 || time > 253402214400000L || text == null
                || text.length() > MessageText.INPUT_LIMIT || text.indexOf(0) >= 0) {
            throw new IOException("备份消息内容、编号或时间无效");
        }
        if (sender != null && sender.length() > 128 || replySender != null && replySender.length() > 128
                || preview != null && preview.length() > 512 || reply < 0) {
            throw new IOException("备份引用信息无效");
        }
        if (fileCount > 20) throw new IOException("备份附件数量无效");
    }

    private static void checkFile(int id, String name, long size) throws IOException {
        if (id < 0 || size < 0 || !Protocol.safeName(name)) throw new IOException("备份附件信息无效，请检查附件名或大小");
    }

    static JSONObject validate(JSONObject bundle)throws IOException {
        try {
            if(bundle.getInt("format")!=1)throw new IOException("备份版本不支持");
            JSONArray contacts = bundle.getJSONArray("contacts");
            checkContactCount(contacts.length());
            Set<String> ids=new HashSet<>();int count=0;
            for(int i=0;i<contacts.length();i++) {
                JSONObject contact=contacts.getJSONObject(i);String id=contact.getString("id");
                checkContact(id, string(contact, "name"), string(contact, "note"), string(contact, "avatar"));
                if (!ids.add(id)) throw new IOException("备份联系人信息无效或重复");
                JSONArray messages=contact.getJSONArray("messages");count+=messages.length();if(count>100000)throw new IOException("单份备份最多 100000 条记录，请分联系人导出");
                Set<String> messagesSeen=new HashSet<>();
                for(int j=0;j<messages.length();j++) {
                    JSONObject message = messages.getJSONObject(j);
                    long packet = message.getLong("packet");
                    JSONArray files = message.getJSONArray("files");
                    checkMessage(packet, message.getLong("time"), message.getString("text"), string(message, "sender"),
                            message.optLong("replyPacket"), string(message, "replySender"), string(message, "replyPreview"),
                            files.length());
                    if (!messagesSeen.add(packet + ":" + message.getBoolean("outgoing"))) {
                        throw new IOException("备份消息内容、编号或时间无效");
                    }
                    Set<Integer> filesSeen = new HashSet<>();
                    for (int index = 0; index < files.length(); index++) {
                        JSONObject file = files.getJSONObject(index);
                        int fileId = file.getInt("id");
                        if (!filesSeen.add(fileId)) throw new IOException("备份附件信息无效");
                        checkFile(fileId, file.getString("name"), file.getLong("size"));
                    }
                }
            }
            return bundle;
        }catch(JSONException failure){throw new IOException("备份内容格式无效，原记录未更改",failure);}
    }
    static JSONObject decode(byte[] encrypted)throws IOException {
        try{return validate(new JSONObject(new String(HistoryCipher.decode(encrypted),StandardCharsets.UTF_8)));}
        catch(JSONException error){throw new IOException("备份内容格式无效",error);}
    }
    static byte[] encode(JSONObject bundle) throws IOException { return encode(bundle, null); }
    static byte[] encode(JSONObject bundle, String password) throws IOException {
        return HistoryCipher.encode(validate(bundle).toString().getBytes(StandardCharsets.UTF_8), password);
    }
    static JSONArray contactsWithMessages(JSONArray contacts)throws JSONException {
        JSONArray result=new JSONArray();
        for(int i=0;i<contacts.length();i++){JSONObject contact=contacts.getJSONObject(i);if(contact.optLong("messageCount",contact.getJSONArray("messages").length())>0)result.put(contact);}
        return result;
    }
    static JSONObject export(ChatStore store,Set<String> selected)throws IOException {
        SQLiteDatabase db=store.getReadableDatabase();db.beginTransaction();
        try {
            JSONArray contacts=new JSONArray();int count=0;
            for(ChatStore.Conversation item:store.backupConversations()) {
                if(selected!=null&&!selected.contains(item.peer.id()))continue;
                JSONObject contact=contact(item);JSONArray messages=new JSONArray();
                try(Cursor cursor=db.rawQuery("SELECT packet,outgoing,time,text,files,reply_packet,reply_outgoing,reply_sender,reply_preview FROM messages WHERE peer=? ORDER BY time,id",new String[]{item.peer.id()})) {
                    while(cursor.moveToNext()) {
                        if(++count>100000)throw new IOException("单份备份最多 100000 条记录，请分联系人导出");
                        JSONArray files=new JSONArray();for(Protocol.Attachment file:Protocol.parseStoredFiles(cursor.getString(4)))files.put(new JSONObject().put("id",file.id).put("name",file.name).put("size",file.size));
                        messages.put(new JSONObject().put("packet",cursor.getLong(0)).put("outgoing",cursor.getInt(1)!=0).put("time",cursor.getLong(2)).put("text",cursor.getString(3)).put("sender",cursor.getInt(1)!=0?"我":item.peer.name)
                            .put("files",files).put("replyPacket",cursor.getLong(5)).put("replyOutgoing",cursor.getInt(6)!=0).put("replySender",cursor.getString(7)).put("replyPreview",cursor.getString(8)));
                    }
                }
                contact.put("messages",messages);contacts.put(contact);
            }
            JSONObject bundle=new JSONObject().put("format",1).put("contacts",contacts);validate(bundle);db.setTransactionSuccessful();return bundle;
        }catch(JSONException failure){throw new IOException("无法创建备份",failure);}
        finally{db.endTransaction();}
    }
    static int importSelected(ChatStore store,JSONObject bundle,Set<String> selected)throws IOException {
        validate(bundle);JSONArray contacts;
        try{
            contacts=contactsWithMessages(bundle.getJSONArray("contacts"));boolean any=false;
            for(int i=0;i<contacts.length();i++)if(selected.contains(contacts.getJSONObject(i).getString("id")))any=true;
            if(!any)throw new IOException("所选联系人没有可导入的聊天记录");
        }catch(JSONException error){throw new IOException("备份联系人无效",error);}
        SQLiteDatabase db=store.getWritableDatabase();db.beginTransaction();int added=0;
        try {
            for(int i=0;i<contacts.length();i++) {
                JSONObject contact=contacts.getJSONObject(i);String id=contact.getString("id");if(!selected.contains(id))continue;
                LanNode.Peer peer=store.findPeer(id);
                if(peer==null){java.net.InetSocketAddress endpoint;try{endpoint=LanNode.endpoint(string(contact,"endpoint"));}catch(IOException|IllegalArgumentException invalid){endpoint=LanNode.endpoint("127.0.0.1:2425");}
                    peer=new LanNode.Peer(endpoint,string(contact,"login"),string(contact,"host"),string(contact,"name"),string(contact,"group"));peer.conversationId=id;peer.deviceId=Protocol.normalizeDeviceId(string(contact,"deviceId"));peer.avatar=Protocol.normalizeAvatar(string(contact,"avatar"));store.peer(peer);store.edit(id,string(contact,"note"),false);
                }
                JSONArray messages=contact.getJSONArray("messages");
                for(int m=0;m<messages.length();m++) {
                    JSONObject entry=messages.getJSONObject(m);long packet=entry.getLong("packet");boolean outgoing=entry.getBoolean("outgoing");String[] key={id,Long.toString(packet),outgoing?"1":"0"};
                    if(DatabaseUtils.longForQuery(db,"SELECT COUNT(*) FROM messages WHERE peer=? AND packet=? AND outgoing=?",key)>0||DatabaseUtils.longForQuery(db,"SELECT COUNT(*) FROM deleted_messages WHERE peer=? AND packet=? AND outgoing=?",key)>0)continue;
                    LanNode.Message message=new LanNode.Message();message.number=packet;message.outgoing=outgoing;message.time=entry.getLong("time");message.text=entry.getString("text");message.state="已导入记录";
                    message.replyPacket=entry.optLong("replyPacket");message.replyOutgoing=entry.optBoolean("replyOutgoing");message.replySender=string(entry,"replySender");message.replyPreview=string(entry,"replyPreview");
                    JSONArray files=entry.getJSONArray("files");for(int f=0;f<files.length();f++){JSONObject file=files.getJSONObject(f);message.files.add(new Protocol.Attachment(file.getInt("id"),file.getString("name"),file.getLong("size"),0));}
                    store.message(peer,message,false,true);
                    for(Protocol.Attachment file:message.files)store.transfer(ChatService.fileKey(id,packet,file.id,outgoing),id,packet,0,"已导入记录");
                    added++;
                }
                // 导入旧消息不能将联系人最近预览倒退到备份末尾。
                try(Cursor last=db.rawQuery("SELECT text,files,time FROM messages WHERE peer=? ORDER BY time DESC,id DESC LIMIT 1",new String[]{id})) {
                    if(last.moveToFirst()){String preview=last.getString(0);List<Protocol.Attachment> files=Protocol.parseStoredFiles(last.getString(1));if(preview.isEmpty()&&!files.isEmpty())preview="[文件] "+files.get(0).name;db.execSQL("UPDATE peers SET preview=?,time=? WHERE id=?",new Object[]{MessageText.normalizeLineBreaks(preview).replace('\n',' '),last.getLong(2),id});}
                }
            }
            db.setTransactionSuccessful();return added;
        }catch(JSONException error){throw new IOException("备份内容无效，导入已回滚",error);}
        finally{db.endTransaction();}
    }
    static int associate(ChatStore store,String sourceId,ChatStore.Conversation target)throws IOException {
        if(sourceId.equals(target.peer.id()))throw new IOException("请选择不同的旧会话");
        SQLiteDatabase db=store.getWritableDatabase();db.beginTransaction();
        try{
            JSONArray contacts=export(store,Collections.singleton(sourceId)).getJSONArray("contacts");
            if(contacts.length()!=1||contacts.getJSONObject(0).getJSONArray("messages").length()==0)throw new IOException("旧会话没有可合并的记录");
            JSONArray messages=contacts.getJSONObject(0).getJSONArray("messages");
            for(int i=0;i<messages.length();i++){
                JSONObject entry=messages.getJSONObject(i);long packet=associatedPacket(sourceId,entry.getLong("packet"),entry.getBoolean("outgoing"));entry.put("packet",packet);
                if(entry.optLong("replyPacket")>0)entry.put("replyPacket",associatedPacket(sourceId,entry.getLong("replyPacket"),entry.optBoolean("replyOutgoing")));
                LanNode.Message existing=store.findMessage(target.peer.id(),packet,entry.getBoolean("outgoing"));
                if(existing!=null){
                    boolean same="已导入记录".equals(existing.state)&&existing.text.equals(entry.getString("text"))&&existing.time==entry.getLong("time")&&existing.replyPacket==entry.optLong("replyPacket")&&existing.replyOutgoing==entry.optBoolean("replyOutgoing");
                    JSONArray files=entry.getJSONArray("files");same&=existing.files.size()==files.length();
                    for(int f=0;same&&f<files.length();f++){JSONObject file=files.getJSONObject(f);Protocol.Attachment previous=existing.files.get(f);same=previous.id==file.getInt("id")&&previous.size==file.getLong("size")&&previous.name.equals(file.getString("name"));}
                    if(!same)throw new IOException("旧记录编号与当前会话冲突，未合并；原记录保留");
                }
            }
            JSONObject linked=contact(target).put("messages",messages);
            int added=importSelected(store,new JSONObject().put("format",1).put("contacts",new JSONArray().put(linked)),Collections.singleton(target.peer.id()));
            db.setTransactionSuccessful();return added;
        }catch(JSONException invalid){throw new IOException("旧会话记录无效，未合并",invalid);}finally{db.endTransaction();}
    }
    private static long associatedPacket(String peer,long packet,boolean outgoing){
        String hash=SecureIdentity.hash(("FeiQ history association 1\n"+peer+"\n"+packet+"\n"+(outgoing?"1":"0")).getBytes(StandardCharsets.UTF_8));
        return (1L<<60)|Long.parseLong(hash.substring(0,14),16);
    }
}
