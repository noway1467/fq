package org.feiqlight.android;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.CancellationSignal;
import android.provider.DocumentsContract;
import org.feiqlight.android.core.LanNode;
import java.io.*;

final class DocumentSource implements LanNode.Source {
    private final ContentResolver resolver;
    private final Uri uri,grant;
    private final String name;
    private final long size,modified;
    private final SharedFiles.FileStat fileStat;
    private android.system.StructStat identity;
    private String relative;
    DocumentSource(Context context,Uri uri)throws IOException {
        this(context,uri,findGrant(context,uri));
    }
    DocumentSource(Context context, Uri uri, LanNode.Transfer task) throws IOException {
        this(context, uri, findGrant(context, uri), android.system.Os::fstat, task);
    }
    private static Uri findGrant(Context context,Uri uri) {
        for(UriPermission permission:context.getContentResolver().getPersistedUriPermissions())if(permission.isReadPermission()){
            Uri grant = permission.getUri();
            if (covers(grant, uri)) return grant;
        }
        return uri;
    }
    static boolean covers(Uri grant, Uri uri) {
        return grant.equals(uri) || DocumentsContract.isTreeUri(grant) && DocumentsContract.isTreeUri(uri)
                && java.util.Objects.equals(grant.getAuthority(), uri.getAuthority())
                && DocumentsContract.getTreeDocumentId(grant).equals(DocumentsContract.getTreeDocumentId(uri));
    }
    DocumentSource(Context context,Uri uri,Uri grant,String relative)throws IOException {this(context,uri,grant);this.relative=relative;}
    DocumentSource(Context context, Uri uri, Uri grant, String relative, LanNode.Transfer task) throws IOException {
        this(context, uri, grant, android.system.Os::fstat, task);
        this.relative = relative;
    }
    DocumentSource(Context context,Uri uri,Uri grant)throws IOException {
        this(context,uri,grant,android.system.Os::fstat);
    }
    DocumentSource(Context context,Uri uri,Uri grant,SharedFiles.FileStat fileStat)throws IOException {
        this(context, uri, grant, fileStat, null);
    }
    private DocumentSource(Context context, Uri uri, Uri grant, SharedFiles.FileStat fileStat,
                           LanNode.Transfer task) throws IOException {
        this.fileStat=fileStat;
        resolver=context.getContentResolver();this.uri=uri;this.grant=grant;
        if(uri==null||!"content".equals(uri.getScheme())||!DocumentsContract.isDocumentUri(context,uri))throw new IOException("来源不是可恢复的系统文档");
        if (!covers(grant, uri)) throw new IOException("文件不在授权目录内");
        boolean granted=false;for(UriPermission permission:resolver.getPersistedUriPermissions())if(permission.isReadPermission()&&permission.getUri().equals(grant))granted=true;
        if(!granted)throw new IOException("来源没有持久只读授权");
        CancellationSignal signal = new CancellationSignal();
        Closeable cancel = signal::cancel;
        if (task != null) task.attachInput(cancel);
        try {
            try (Cursor cursor = resolver.query(uri, new String[] {
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, signal)) {
                if (cursor == null || !cursor.moveToFirst() || cursor.isNull(1) || cursor.isNull(2))
                    throw new IOException("来源未提供稳定的大小和修改时间");
                String suppliedName = cursor.getString(0);
                name = suppliedName == null || suppliedName.isEmpty() ? "文件" : suppliedName;
                size = cursor.getLong(1);
                modified = cursor.getLong(2);
                if (size < 0 || modified <= 0) throw new IOException("来源元数据不稳定");
            }
            try (InputStream ignored = open(0, signal)) { }
        } catch (RuntimeException error) {
            throw new IOException("来源读取已取消或权限不可用", error);
        } finally {
            if (task != null) task.detachInput(cancel);
        }
    }
    public String key(){return uri.toString();}public String name(){return name;}public long size(){return size;}public long modified(){return modified;}
    public boolean verifiedUnchanged()throws IOException {if(identity==null)return false;try(InputStream ignored=open(0)){return true;}}
    public String relativePath(){return relative;}
    String identityKey() {
        if (android.os.Build.VERSION.SDK_INT < 27 || identity == null) return "";
        return identity.st_dev + "/" + identity.st_ino + "/" + identity.st_mtim.tv_sec + "/" + identity.st_mtim.tv_nsec
                + "/" + identity.st_ctim.tv_sec + "/" + identity.st_ctim.tv_nsec;
    }
    void check()throws IOException {check(null);}
    void check(CancellationSignal cancellation)throws IOException {
        if(cancellation!=null)cancellation.throwIfCanceled();
        boolean granted=false;
        for(UriPermission permission:resolver.getPersistedUriPermissions())if(permission.isReadPermission()&&permission.getUri().equals(grant))granted=true;
        if(!granted)throw new IOException("文件来源权限已失效");
        String[] columns = {DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED};
        try (Cursor cursor = resolver.query(uri, columns, null, cancellation)) {
            if (cursor == null || !cursor.moveToFirst() || cursor.isNull(0) || cursor.isNull(1)
                    || cursor.getLong(0) < 0 || cursor.getLong(1) <= 0) {
                throw new IOException("来源未提供稳定的大小和修改时间");
            }
            if (cursor.getLong(0) != size || cursor.getLong(1) != modified) {
                throw new LanNode.SourceChangedException("文件来源已改变，请重新选择发送", null);
            }
        } catch (RuntimeException error) {
            throw new IOException("文件来源权限已失效", error);
        }
    }
    public InputStream open(long offset)throws IOException {return open(offset,null);}
    InputStream open(long offset,CancellationSignal cancellation)throws IOException {
        check(cancellation);
        ParcelFileDescriptor descriptor;
        try{descriptor=resolver.openFileDescriptor(uri,"r",cancellation);}
        catch(RuntimeException error){throw new IOException("文件来源权限已失效",error);}
        if(descriptor==null)throw new IOException("文件来源不可读");ParcelFileDescriptor.AutoCloseInputStream input=new ParcelFileDescriptor.AutoCloseInputStream(descriptor);
        try{
            if (cancellation != null) cancellation.throwIfCanceled();
            long actualSize = descriptor.getStatSize();
            if (actualSize < 0) throw new IOException("来源未提供稳定的大小和修改时间");
            if (actualSize != size) throw new LanNode.SourceChangedException("文件大小已改变", null);
            if(android.os.Build.VERSION.SDK_INT>=27)try {
                android.system.StructStat current=fileStat.read(descriptor.getFileDescriptor());
                if(android.system.OsConstants.S_ISREG(current.st_mode)&&current.st_ino!=0) {
                    if(identity!=null&&(identity.st_dev!=current.st_dev||identity.st_ino!=current.st_ino||identity.st_size!=current.st_size
                        ||identity.st_mtim.tv_sec!=current.st_mtim.tv_sec||identity.st_mtim.tv_nsec!=current.st_mtim.tv_nsec
                        ||identity.st_ctim.tv_sec!=current.st_ctim.tv_sec||identity.st_ctim.tv_nsec!=current.st_ctim.tv_nsec)) {
                        throw new LanNode.SourceChangedException("文件来源已修改或替换，请重新选择发送", null);
                    }
                    if(identity==null)identity=current;
                }else if(identity!=null)throw new IOException("无法核对原文件身份，请重新选择发送");
            }catch(android.system.ErrnoException unavailable){
                // 描述符不提供可靠身份时继续完整哈希；已核验的旧身份不能在重试时降级放行。
                if(identity!=null)throw new IOException("无法核对原文件身份，请重新选择发送",unavailable);
            }
            input.getChannel().position(offset);return input;
        } catch (IOException | RuntimeException error) {
            try { input.close(); }
            catch (IOException closeError) { error.addSuppressed(closeError); }
            if (error instanceof LanNode.SourceChangedException) throw (LanNode.SourceChangedException) error;
            throw new IOException("文件来源不支持续传或已变化", error);
        }
    }
}
