package org.feiqlight.android;

import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import org.json.*;
import org.feiqlight.android.core.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class HistoryArchive {
    private HistoryArchive(){}
    static String string(JSONObject object,String key){return object.isNull(key)?"":object.optString(key,"");}
    static JSONObject contact(ChatStore.Conversation item)throws JSONException {
        LanNode.Peer peer=item.peer;
        return new JSONObject().put("id",peer.id()).put("name",peer.name).put("note",item.note).put("avatar",peer.avatar).put("deviceId",peer.deviceId)
            .put("endpoint",peer.endpoint.getAddress().getHostAddress()+":"+peer.endpoint.getPort()).put("login",peer.login).put("host",peer.host).put("group",peer.group);
    }
    static JSONObject validate(JSONObject bundle)throws IOException {
        try {
            if(bundle.getInt("format")!=1)throw new IOException("备份版本不支持");
            JSONArray contacts=bundle.getJSONArray("contacts");if(contacts.length()>2000)throw new IOException("单份备份最多 2000 个联系人");
            Set<String> ids=new HashSet<>();int count=0;
            for(int i=0;i<contacts.length();i++) {
                JSONObject contact=contacts.getJSONObject(i);String id=contact.getString("id");
                if(id.isEmpty()||id.length()>256||id.indexOf(0)>=0||!ids.add(id)||string(contact,"name").length()>128||string(contact,"note").length()>64||string(contact,"avatar").length()>256000)throw new IOException("备份联系人信息无效或重复");
                JSONArray messages=contact.getJSONArray("messages");count+=messages.length();if(count>100000)throw new IOException("单份备份最多 100000 条记录，请分联系人导出");
                Set<String> messagesSeen=new HashSet<>();
                for(int j=0;j<messages.length();j++) {
                    JSONObject message=messages.getJSONObject(j);long packet=message.getLong("packet"),time=message.getLong("time");String text=message.getString("text");
                    if(packet<=0||time<0||time>253402214400000L||text.length()>MessageText.INPUT_LIMIT||text.indexOf(0)>=0||!messagesSeen.add(packet+":"+message.getBoolean("outgoing")))throw new IOException("备份消息内容、编号或时间无效");
                    if(string(message,"sender").length()>128||string(message,"replySender").length()>128||string(message,"replyPreview").length()>512||message.optLong("replyPacket")<0)throw new IOException("备份引用信息无效");
                    JSONArray files=message.getJSONArray("files");if(files.length()>20)throw new IOException("备份附件数量无效");Set<Integer> filesSeen=new HashSet<>();
                    for(int f=0;f<files.length();f++){JSONObject file=files.getJSONObject(f);int fileId=file.getInt("id");if(fileId<0||!filesSeen.add(fileId)||file.getLong("size")<0||!Protocol.safeName(file.getString("name")))throw new IOException("备份附件信息无效");}
                }
            }
            return bundle;
        }catch(JSONException failure){throw new IOException("备份内容格式无效，原记录未更改",failure);}
    }
    static JSONObject decode(byte[] encrypted)throws IOException {
        try{return validate(new JSONObject(new String(HistoryCipher.decode(encrypted),StandardCharsets.UTF_8)));}
        catch(JSONException error){throw new IOException("备份内容格式无效",error);}
    }
    static byte[] encode(JSONObject bundle)throws IOException {return HistoryCipher.encode(validate(bundle).toString().getBytes(StandardCharsets.UTF_8));}
    static JSONArray contactsWithMessages(JSONArray contacts)throws JSONException {
        JSONArray result=new JSONArray();
        for(int i=0;i<contacts.length();i++){JSONObject contact=contacts.getJSONObject(i);if(contact.getJSONArray("messages").length()>0)result.put(contact);}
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
