package org.feiqlight.android;

import android.content.*;
import android.net.Uri;
import android.provider.DocumentsContract;
import org.feiqlight.android.core.*;
import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** SAF 目录保存完整加密副本；SQLite 保持在应用私有区，不把数据库文件直接放进文档提供方。 */
final class HistoryMirror implements AutoCloseable {
    private final ChatService service;
    private final ExecutorService writer=Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean scheduled=new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicLong revision=new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean closed;
    private volatile boolean dirty;
    private boolean flushing;
    private long firstDirty;
    private final Runnable flush=this::flush;
    private synchronized void flush(){
        if(closed||flushing)return;
        flushing=true;
        writer.execute(()->{
            long before=revision.get();
            try{if(dirty)save(null,null);}
            finally{synchronized(this){flushing=false;scheduled.set(false);if(dirty&&before!=revision.get())schedule();}}
        });
    }
    HistoryMirror(ChatService service){this.service=service;}
    private SharedPreferences prefs(){return service.getSharedPreferences("history_storage",0);}
    String location(){return prefs().getString("tree","");}
    String status(){return prefs().getString("status",location().isEmpty()?"保存在应用内":"等待保存历史副本");}
    void resume(){if(prefs().getBoolean("dirty",false)){dirty=true;schedule();}}
    synchronized void changed(){revision.incrementAndGet();if(!dirty)prefs().edit().putBoolean("dirty",true).apply();dirty=true;schedule();}
    private synchronized void schedule(){
        if(closed||flushing||location().isEmpty())return;
        long now=android.os.SystemClock.elapsedRealtime();if(!scheduled.get()){scheduled.set(true);firstDirty=now;}
        service.main.removeCallbacks(flush);service.main.postDelayed(flush,Math.min(15000,Math.max(0,60000-(now-firstDirty))));
    }
    synchronized void migrate(Uri tree,int flags,Consumer<String> done) {
        if(closed){service.main.post(()->done.accept("服务已停止，请重新打开聊天记录管理"));return;}
        writer.execute(()->{
            try {
                if(!DocumentsContract.isTreeUri(tree))throw new IOException("请选择系统授权的文件夹");
                int grant=flags&(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                if(grant!=(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION))throw new IOException("目录需要读写权限");
                DocumentGrants.get(service).takePermanent(tree,grant);
                save(tree,done);
            }catch(Exception error){service.main.post(()->done.accept("迁移未完成："+error.getMessage()));}
        });
    }
    private boolean save(Uri requested,Consumer<String> done) {
        Uri created=null;
        long savingRevision=revision.get();
        try {
            String previousTree=location();Uri tree=requested!=null?requested:previousTree.isEmpty()?null:Uri.parse(previousTree);if(tree==null)return true;
            ContentResolver resolver=service.getContentResolver();
            Uri parent=DocumentsContract.buildDocumentUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree));
            Set<String> existing=new HashSet<>();Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,DocumentsContract.getTreeDocumentId(tree));
            try(android.database.Cursor cursor=resolver.query(children,new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID},(android.os.Bundle)null,null)) {
                if(cursor==null)throw new IOException("无法核对保存目录中的已有文件");
                while(cursor.moveToNext()){if(existing.size()>=100000)throw new IOException("所选目录文件过多，请选择独立文件夹");existing.add(cursor.getString(0));}
            }
            Uri candidate=DocumentsContract.createDocument(resolver,parent,"application/octet-stream","飞Q历史-"+System.currentTimeMillis()+"-"+UUID.randomUUID().toString().substring(0,8)+".fqh");
            if(candidate!=null&&existing.contains(DocumentsContract.getDocumentId(candidate)))throw new IOException("目录返回已有文件，已保留原文件并停止写入");
            created=candidate;
            if(created==null)throw new IOException("无法在所选目录创建副本");
            MessageDigest digest=MessageDigest.getInstance("SHA-256");
            try(OutputStream raw=resolver.openOutputStream(created,"wt")){
                if(raw==null)throw new IOException("无法写入历史副本");
                try(java.security.DigestOutputStream output=new java.security.DigestOutputStream(raw,digest);ChatStore reader=new ChatStore(service)){HistoryCipher.encodeStream(output,plain->HistoryArchive.writeStream(reader,plain));}
            }
            byte[] expected=digest.digest();MessageDigest check=MessageDigest.getInstance("SHA-256");
            try(InputStream raw=resolver.openInputStream(created)){
                if(raw==null)throw new IOException("无法校验历史副本");
                try(java.security.DigestInputStream input=new java.security.DigestInputStream(raw,check)){byte[] block=new byte[65536];while(input.read(block)>=0){}}
            }
            if(!MessageDigest.isEqual(expected,check.digest()))throw new IOException("历史副本写入校验失败");
            String current=prefs().getString("current",""),older=prefs().getString("previous",""),oldStatus=status();
            String result="已保存 "+new java.text.SimpleDateFormat("MM-dd HH:mm:ss",Locale.CHINA).format(new Date());
            if(!prefs().edit().putString("tree",tree.toString()).putString("current",created.toString()).putString("previous",tree.toString().equals(previousTree)?current:"").putString("status",result).commit()) {
                prefs().edit().putString("tree",previousTree).putString("current",current).putString("previous",older).putString("status",oldStatus).commit();throw new IOException("保存目录设置失败，原目录继续使用");
            }
            created=null;
            synchronized (this) {
                if (savingRevision == revision.get()) {
                    dirty = false;
                    prefs().edit().putBoolean("dirty", false).apply();
                } else if (requested != null) {
                    schedule();
                }
            }
            if(requested==null&&!older.isEmpty())try{DocumentsContract.deleteDocument(resolver,Uri.parse(older));}catch(IOException|RuntimeException failure){result+="；旧副本未能清理";prefs().edit().putString("status",result).apply();}
            if(done!=null){String message="已切换到所选文件夹并校验副本，原目录副本保留";service.main.post(()->done.accept(message));}
            return true;
        }catch(Exception error) {
            String message="历史副本未更新："+error.getMessage();prefs().edit().putString("status",message).apply();
            if(created!=null)try{DocumentsContract.deleteDocument(service.getContentResolver(),created);}catch(IOException|RuntimeException cleanup){message+="；不完整副本未能清理";}
            if(done!=null){String result=message;service.main.post(()->done.accept(result));}
            return false;
        }
    }
    synchronized void useInternal(Consumer<String> done){if(closed){service.main.post(()->done.accept("服务已停止，请重新打开聊天记录管理"));return;}writer.execute(()->{String old=location(),previousStatus=status();boolean saved=prefs().edit().remove("tree").putString("status","保存在应用内，原文件夹副本保留").commit();if(!saved)prefs().edit().putString("tree",old).putString("status",previousStatus).commit();service.main.post(()->done.accept(saved?"已使用应用内保存，原文件夹副本保留":"设置保存失败"));});}
    @Override public synchronized void close(){if(closed)return;closed=true;service.main.removeCallbacks(flush);if(dirty)writer.execute(()->{if(dirty)save(null,null);});writer.shutdown();}
}
