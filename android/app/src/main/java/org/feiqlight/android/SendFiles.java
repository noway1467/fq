package org.feiqlight.android;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import org.feiqlight.android.core.Protocol;
import org.feiqlight.android.core.LanNode;
import android.os.CancellationSignal;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class SendFiles {
    private static final String DIGEST_PLACEHOLDER = String.join("", Collections.nCopies(64, "0"));
    static int limit(SharedPreferences prefs,String key,int fallback){int value=prefs.getInt(key,fallback);return value>=100&&value<=50000?value:fallback;}
    static int batchLimit(Context context){return limit(context.getSharedPreferences("settings",Context.MODE_PRIVATE),"batch_file_limit",5000);}
    static final class Entry {final Uri uri;final String relative;final long size;Entry(Uri uri,String relative){this(uri,relative,-1);}Entry(Uri uri,String relative,long size){this.uri=uri;this.relative=relative;this.size=size;}}
    static int batchEnd(List<Entry> entries, int start) throws IOException {
        int remaining = Protocol.FOLDER_LIST_BYTES;
        int limit = Math.min(entries.size(), start + Protocol.MAX_ATTACHMENTS_PER_MESSAGE);
        int end = start;
        while (end < limit) {
            String path = entries.get(end).relative;
            String name = path.substring(path.lastIndexOf('/') + 1);
            Protocol.Attachment file = new Protocol.Attachment(end - start, name, Long.MAX_VALUE, Long.MAX_VALUE);
            file.relativePath = path;
            file.sha256 = DIGEST_PLACEHOLDER;
            int bytes = Protocol.files(Collections.singletonList(file)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes > remaining) break;
            remaining -= bytes;
            end++;
        }
        if (end == start) throw new IOException("文件路径过长，无法生成邀请");
        return end;
    }

    static List<Entry> folder(Context context,Uri tree)throws IOException {
        return folder(context,tree,1000);
    }
    static List<Entry> folder(Context context,Uri tree,int limit)throws IOException {
        return folder(context,tree,limit,null);
    }
    static List<Entry> folder(Context context,Uri tree,int limit,LanNode.Transfer task)throws IOException {
        if(tree==null||!"content".equals(tree.getScheme())||!DocumentsContract.isTreeUri(tree))throw new IOException("请选择系统授权的文件夹");
        CancellationSignal signal=new CancellationSignal();Closeable cancel=signal::cancel;if(task!=null)task.attachInput(cancel);
        try {
        String id=DocumentsContract.getTreeDocumentId(tree),name;
        try(Cursor cursor=context.getContentResolver().query(DocumentsContract.buildDocumentUriUsingTree(tree,id),new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},null,signal)){if(cursor==null||!cursor.moveToFirst())throw new IOException("文件夹不可读");name=cursor.getString(0);}
        List<Entry> files=new ArrayList<>();walk(context.getContentResolver(),tree,id,name,files,new HashSet<>(),limit,task,signal);if(files.isEmpty())throw new IOException("文件夹没有可发送的文件");return files;
        }finally{if(task!=null)task.detachInput(cancel);}
    }
    private static void walk(ContentResolver resolver,Uri tree,String parent,String relative,List<Entry> files,Set<String> visited,int limit,LanNode.Transfer task,CancellationSignal signal)throws IOException {
        if(task!=null)ChatService.checkTransfer(task);
        if(!Protocol.safeRelativePath(relative)||!visited.add(parent))throw new IOException("文件夹包含循环或不安全路径");
        try(Cursor cursor=resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree,parent),new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_DISPLAY_NAME,DocumentsContract.Document.COLUMN_MIME_TYPE,DocumentsContract.Document.COLUMN_SIZE},null,signal)){
            if(cursor==null)throw new IOException("文件夹不可读");while(cursor.moveToNext()){
                if(task!=null)ChatService.checkTransfer(task);
                String path=relative+"/"+cursor.getString(1),id=cursor.getString(0);if(!Protocol.safeRelativePath(path))throw new IOException("文件夹层级或名称不安全");
                if(DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2)))walk(resolver,tree,id,path,files,visited,limit,task,signal);
                else {if(files.size()>=limit)throw new IOException("单批最多 "+limit+" 个文件，可在设置中调整");int sizeColumn=cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE);files.add(new Entry(DocumentsContract.buildDocumentUriUsingTree(tree,id),path,sizeColumn<0||cursor.isNull(sizeColumn)?-1:cursor.getLong(sizeColumn)));}
            }
        }
    }
}
