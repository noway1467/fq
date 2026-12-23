package org.feiqlight.android;

import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;
import org.feiqlight.android.core.LanNode;
import org.feiqlight.android.core.Protocol;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.MessageDigest;
import java.util.*;

/** 默认保存到下载目录；外部提交失败时保留应用内完整文件。 */
final class ReceivedStorage {
    static final String TREE="receive_tree", AUTO="auto_receive";
    static final String AUTO_RETRY="auto_retry_transfers";
    static final String UNAVAILABLE="保存目录不可访问，请重新授权";
    static final class UnavailableException extends IOException {
        UnavailableException() { super(UNAVAILABLE); }
    }
    static final String DEFAULT_FOLDER=Environment.DIRECTORY_DOWNLOADS+"/FeiQ";
    private static final Object creationGate=new Object();
    private final Context context;
    ReceivedStorage(Context context) { this.context=context; }
    SharedPreferences settings() { return context.getSharedPreferences("settings",Context.MODE_PRIVATE); }
    private SharedPreferences locations() { return context.getSharedPreferences("received_locations",Context.MODE_PRIVATE); }
    boolean automatic() { return settings().getBoolean(AUTO,true); }
    boolean autoRetry() { return settings().getBoolean(AUTO_RETRY,false); }
    static boolean autoRetryReceiveState(String state,boolean automatic) {
        return org.feiqlight.android.core.ReceiveRetry.legacy(state).eligible(automatic);
    }
    Uri tree() {
        SharedPreferences prefs = settings();
        synchronized (prefs) {
            String value = prefs.getString(TREE, "");
            return value.isEmpty() ? null : Uri.parse(value);
        }
    }
    Uri saved(File file) { String value=locations().getString(file.getName(),""); return value.isEmpty()?null:Uri.parse(value); }
    Uri savedTree(File file) { String value=locations().getString(file.getName()+".tree",""); return value.isEmpty()?null:Uri.parse(value); }
    String savedPath(File file) { return locations().getString(file.getName()+".path",DEFAULT_FOLDER); }
    String originalName(File file) { return locations().getString(file.getName()+".name",""); }
    String relativePath(File file) { return locations().getString(file.getName()+".relative",null); }
    private boolean download(Uri uri) {
        if(uri==null||!"content".equals(uri.getScheme())||!"media".equals(uri.getAuthority()))return false;
        List<String> parts=uri.getPathSegments();
        return parts.size()==3&&(parts.get(0).equals("external_primary")||parts.get(0).equals("external"))
                &&(parts.get(1).equals("downloads")||parts.get(1).equals("file"))&&parts.get(2).matches("[0-9]+");
    }
    Uri existingSaved(File file) {
        Uri document, folder;
        String revision, parent, relative;
        synchronized (locations()) {
            document = saved(file);
            folder = savedTree(file);
            revision = locations().getString(file.getName() + ".revision", "");
            parent = locations().getString(file.getName() + ".parent", null);
            relative = relativePath(file);
        }
        if (document == null) return null;
        boolean media = download(document);
        try {
            if (!media && (folder == null || !Objects.equals(folder.getAuthority(), document.getAuthority())
                    || !DocumentsContract.isDocumentUri(context, document))) return null;
            String[] columns = media ? new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.MIME_TYPE}
                    : new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_MIME_TYPE};
            try (Cursor cursor = context.getContentResolver().query(document, columns, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(1))) return null;
                    return document.equals(saved(file)) ? document : null;
                }
                if (cursor != null && !complete(cursor)) return null;
                if (media && cursor == null) return null;
            }
        } catch (SecurityException e) {
            return null;
        } catch (RuntimeException e) {
            if (!(e instanceof IllegalArgumentException) && !(e.getCause() instanceof FileNotFoundException)) throw e;
            if (media) return null;
        }
        // SAF 的单文档查询会把暂时断联和文件消失都表示为空。用保存时的直接父目录复核文档 ID。
        if (media || missingFromParent(document, folder, parent, relative)) forgetIfCurrent(file, document, folder, revision);
        return null;
    }
    private static boolean complete(Cursor cursor) {
        return cursor != null && !cursor.getExtras().getBoolean(DocumentsContract.EXTRA_LOADING)
                && cursor.getExtras().getString(DocumentsContract.EXTRA_ERROR) == null;
    }
    private boolean missingFromParent(Uri document, Uri folder, String parent, String relative) {
        String idColumn = DocumentsContract.Document.COLUMN_DOCUMENT_ID;
        String mimeColumn = DocumentsContract.Document.COLUMN_MIME_TYPE;
        ContentResolver resolver = context.getContentResolver();
        try {
            if (parent != null) {
                Uri directory = DocumentsContract.buildDocumentUriUsingTree(folder, parent);
                try (Cursor row = resolver.query(directory, new String[]{mimeColumn}, null, null)) {
                    if (row != null && !complete(row)) return false;
                    if (row != null && row.moveToFirst()) {
                        return DocumentsContract.Document.MIME_TYPE_DIR.equals(row.getString(0))
                                && missingChild(document, folder, parent);
                    }
                } catch (RuntimeException error) {
                    if (!(error instanceof IllegalArgumentException)
                            && !(error.getCause() instanceof FileNotFoundException)) throw error;
                }
            }
            String root = DocumentsContract.getTreeDocumentId(folder);
            boolean knownPath = relative != null && Protocol.safeRelativePath(relative);
            if (parent != null && !parent.equals(root) && !knownPath) return false;
            parent = root;
            // 直接父目录也可能被删。只沿登记的相对路径从可读授权根逐层复核，不推算文档 ID。
            String[] parts = knownPath ? relative.split("/") : new String[]{""};
            for (int i = 0; i < parts.length; i++) {
                Uri directory = DocumentsContract.buildDocumentUriUsingTree(folder, parent);
                try (Cursor row = resolver.query(directory, new String[]{mimeColumn}, null, null)) {
                    if (!complete(row) || !row.moveToFirst()
                            || !DocumentsContract.Document.MIME_TYPE_DIR.equals(row.getString(0))) return false;
                }
                if (i == parts.length - 1) return missingChild(document, folder, parent);
                Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, parent);
                String[] columns = {idColumn, DocumentsContract.Document.COLUMN_DISPLAY_NAME, mimeColumn};
                String child = null;
                try (Cursor rows = resolver.query(children, columns, null, null)) {
                    if (!complete(rows)) return false;
                    while (rows.moveToNext()) {
                        if (parts[i].equalsIgnoreCase(rows.getString(1))
                                && DocumentsContract.Document.MIME_TYPE_DIR.equals(rows.getString(2))) {
                            child = rows.getString(0);
                            break;
                        }
                    }
                }
                if (child == null) return true;
                parent = child;
            }
        } catch (RuntimeException unavailable) {
            return false;
        }
        return false;
    }
    private boolean missingChild(Uri document, Uri folder, String parent) {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(folder, parent);
        String id = DocumentsContract.getDocumentId(document);
        String[] columns = {DocumentsContract.Document.COLUMN_DOCUMENT_ID};
        try (Cursor rows = context.getContentResolver().query(children, columns, null, null)) {
            if (!complete(rows)) return false;
            while (rows.moveToNext()) if (id.equals(rows.getString(0))) return false;
            return true;
        }
    }
    private void forgetIfCurrent(File file,Uri document,Uri folder,String revision) {
        synchronized(locations()){if(document.equals(saved(file))&&Objects.equals(folder,savedTree(file))&&revision.equals(locations().getString(file.getName()+".revision","")))forget(file);}
    }
    Uri readableUri(File file,String name) {return file.isFile()?ReceivedFileProvider.uri(context,file,name):existingSaved(file);}
    boolean exists(File file) { return file.isFile()||existingSaved(file)!=null; }
    enum SourceState { AVAILABLE, MISSING, UNAVAILABLE }

    SourceState outgoingState(LanNode.Message message, int index) {
        String origin = message.localPaths.get(index);
        if (!origin.startsWith("uri:")) {
            File file = new File(origin);
            if (Files.notExists(file.toPath())) return SourceState.MISSING;
            return file.isFile() ? SourceState.AVAILABLE : SourceState.UNAVAILABLE;
        }
        try {
            Uri uri = outgoingUri(message, index);
            if (uri == null) return SourceState.UNAVAILABLE;
            String[] columns = {DocumentsContract.Document.COLUMN_DOCUMENT_ID};
            try (Cursor row = context.getContentResolver().query(uri, columns, null, null)) {
                if (row != null && row.moveToFirst()) return SourceState.AVAILABLE;
                if (row != null && !complete(row)) return SourceState.UNAVAILABLE;
            } catch (RuntimeException error) {
                // 系统提供方会把不存在的文档包装成运行时异常，仍需用目录或只读句柄确认。
                if (!(error instanceof IllegalArgumentException)
                        && !(error.getCause() instanceof FileNotFoundException)) throw error;
            }
            if (DocumentsContract.isTreeUri(uri)) {
                // 文件夹发送保存的相对路径含所选根目录名，授权树已经从这个目录开始。
                String relative = message.files.get(index).relativePath;
                if (relative != null) relative = relative.substring(relative.indexOf('/') + 1);
                return missingFromParent(uri, uri, null, relative) ? SourceState.MISSING : SourceState.UNAVAILABLE;
            }
            // 单文档授权不能枚举父目录。提供方可能把文件不存在转换为 null，复核只读句柄。
            try (android.os.ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(uri, "r")) {
                return descriptor == null ? SourceState.UNAVAILABLE : SourceState.AVAILABLE;
            } catch (FileNotFoundException missing) {
                return SourceState.MISSING;
            }
        } catch (IOException | RuntimeException unavailable) {
            // 第三方文档提供方离线、撤权或元数据异常只影响当前原件，整页仍应正常加载。
            return SourceState.UNAVAILABLE;
        }
    }

    Uri outgoingUri(LanNode.Message message,int index) {
        if(index<0||index>=message.localPaths.size())return null;
        String origin=message.localPaths.get(index);
        if(origin.startsWith("uri:")) {
            Uri uri=Uri.parse(origin.substring(4));if(!"content".equals(uri.getScheme()))return null;
            for (UriPermission permission : context.getContentResolver().getPersistedUriPermissions()) {
                if (permission.isReadPermission() && DocumentSource.covers(permission.getUri(), uri)) return uri;
            }
            return null;
        }
        File file=new File(origin);if(!file.isFile())return null;
        try {return ReceivedFileProvider.uri(context,file,message.files.get(index).name);}catch(IllegalArgumentException error){return null;}
    }
    private void forget(File file) {
        removeLocation(file).apply();
    }
    private SharedPreferences.Editor removeLocation(File file) {
        String key = file.getName();
        return locations().edit().remove(key).remove(key + ".tree").remove(key + ".parent").remove(key + ".size")
                .remove(key + ".hash").remove(key + ".revision").remove(key + ".path");
    }
    String cleanupVersion(File file) throws IOException {
        if(Files.isSymbolicLink(file.toPath()))return null;
        checkReceivedFile(file);
        boolean internal=Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS);
        Uri document=existingSaved(file);
        if(document==null&&saved(file)!=null)return null;
        if(!internal&&document==null)return null;
        String version=internal?file.length()+":"+file.lastModified():"missing";
        if(document==null)return version;
        String sizeColumn=download(document)?MediaStore.MediaColumns.SIZE:DocumentsContract.Document.COLUMN_SIZE;
        String timeColumn=download(document)?MediaStore.MediaColumns.DATE_MODIFIED:DocumentsContract.Document.COLUMN_LAST_MODIFIED;
        try(Cursor cursor=context.getContentResolver().query(document,new String[]{sizeColumn,timeColumn},null,null)) {
            if(cursor==null||!cursor.moveToFirst()||cursor.isNull(0))return null;
            return version+"|"+document+"|"+cursor.getLong(0)+"|"+(cursor.isNull(1)?"unknown":Long.toString(cursor.getLong(1)));
        } catch(SecurityException error){return null;}
    }
    boolean deleteReviewed(File file,String version,LanNode.Transfer task) throws IOException {
        check(task);
        if(version==null||!version.equals(cleanupVersion(file)))return false;
        Uri document=saved(file);
        if(document!=null) {
            String expected=locations().getString(file.getName()+".hash","");
            if(expected.isEmpty())return false;
            try(InputStream input=context.getContentResolver().openInputStream(document)) {
                if(input==null)return false;
                MessageDigest digest=MessageDigest.getInstance("SHA-256");
                byte[] buffer=new byte[65536];int count;
                while((count=input.read(buffer))!=-1){check(task);digest.update(buffer,0,count);}
                if(!expected.equals(Base64.getEncoder().encodeToString(digest.digest())))return false;
            } catch(java.security.NoSuchAlgorithmException error){throw new IllegalStateException(error);}
        }
        check(task);
        if(!version.equals(cleanupVersion(file)))return false;
        delete(file);return true;
    }
    List<File> receivedFiles() throws IOException {
        File directory=new File(context.getFilesDir(),"received");Map<String,File> files=new LinkedHashMap<>();
        File[] internal=directory.listFiles();
        if(internal==null&&directory.exists())throw new IOException("无法读取应用内接收文件");
        if(internal!=null)for(File file:internal)if(!file.getName().endsWith(".part")&&Files.isRegularFile(file.toPath(),LinkOption.NOFOLLOW_LINKS))files.put(file.getName(),file);
        // 只使用飞Q登记的单文件位置，不遍历用户选择的保存目录。
        for(Map.Entry<String,?> entry:locations().getAll().entrySet()) {
            String key=entry.getKey();
            if (key.endsWith(".parent")) continue;
            if(!Protocol.safeName(key)||key.endsWith(".part")||key.endsWith(".tree")||key.endsWith(".pending")||key.endsWith(".size")||key.endsWith(".name")||!(entry.getValue() instanceof String)||!((String)entry.getValue()).startsWith("content://"))continue;
            File file=new File(directory,key);if(!file.isDirectory())files.putIfAbsent(key,file);
        }
        return new ArrayList<>(files.values());
    }
    long bytes(File file) throws IOException {
        long internal=file.isFile()?file.length():0;Uri document=existingSaved(file);if(document==null)return internal;
        if (!document.equals(saved(file))) return internal;
        String sizeColumn=download(document)?MediaStore.MediaColumns.SIZE:DocumentsContract.Document.COLUMN_SIZE;
        try(Cursor cursor=context.getContentResolver().query(document,new String[]{sizeColumn},null,null)) {
            if (cursor == null || !cursor.moveToFirst()) return internal;
            int column=cursor.getColumnIndex(sizeColumn);
            long external=column>=0&&!cursor.isNull(column)?cursor.getLong(column):locations().getLong(file.getName()+".size",0);
            return internal+Math.max(0,external);
        } catch(SecurityException e) {return internal;}
        catch(Exception e) {
            if (e instanceof IllegalArgumentException || e instanceof FileNotFoundException
                    || e.getCause() instanceof FileNotFoundException) return internal;
            throw new IOException("无法读取已接收文件大小",e);
        }
    }
    String folderLabel() { Uri tree=tree(); return tree==null?DEFAULT_FOLDER:DocumentsContract.getTreeDocumentId(tree); }
    void choose(Uri uri,int flags) throws IOException {
        validateTree(uri,flags);setTree(uri);
    }
    void validateTree(Uri uri,int flags) throws IOException {
        if(uri==null||!"content".equals(uri.getScheme())||!DocumentsContract.isTreeUri(uri)) throw new IOException("请选择系统提供的文件夹");
        int permission=Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        if((flags&permission)!=permission) throw new IOException("保存文件夹需要读取和写入授权");
        // 授权失败不能替换原位置；旧目录权限保留给已保存的历史附件。
        DocumentGrants.get(context).takePermanent(uri,permission);
        Uri document=DocumentsContract.buildDocumentUriUsingTree(uri,DocumentsContract.getTreeDocumentId(uri));
        try(Cursor cursor=context.getContentResolver().query(document,new String[]{DocumentsContract.Document.COLUMN_MIME_TYPE,DocumentsContract.Document.COLUMN_FLAGS},null,null)) {
            if(cursor==null||!cursor.moveToFirst()||!DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(0))||(cursor.getLong(1)&DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE)==0) throw new IOException("所选目录不可写，请选择其他文件夹");
        }
    }
    void setTree(Uri uri) throws IOException {
        SharedPreferences prefs = settings();
        synchronized (prefs) {
            boolean hadSetting = prefs.contains(TREE);
            String previous = prefs.getString(TREE, "");
            SharedPreferences.Editor next = prefs.edit();
            if (uri == null) next.remove(TREE);
            else next.putString(TREE, uri.toString());
            // commit 也会先改缓存；读目录与提交共用锁，失败只恢复本次键。
            if (!next.commit()) {
                SharedPreferences.Editor rollback = prefs.edit();
                if (hadSetting) rollback.putString(TREE, previous);
                else rollback.remove(TREE);
                boolean restored = rollback.commit();
                throw new IOException(restored ? "目录设置保存失败，已恢复原选择"
                        : "目录设置保存失败，已恢复本次选择，请检查存储空间后重试");
            }
        }
    }
    void useDefault() throws IOException { setTree(null); }
    private void checkReceivedFile(File file) throws IOException {
        File received=new File(context.getFilesDir(),"received").getCanonicalFile();
        if(!received.equals(file.getCanonicalFile().getParentFile())||file.isDirectory()||file.getName().endsWith(".part"))throw new IOException("只能操作应用内接收区的正式文件");
    }
    void delete(File file) throws IOException {
        checkReceivedFile(file);
        discardPending(file);
        Uri document = existingSaved(file);
        if (document == null && saved(file) != null) throw new IOException(UNAVAILABLE);
        if (document != null) {
            ContentResolver resolver = context.getContentResolver();
            try {
                boolean deleted = download(document) ? resolver.delete(document, null, null) == 1
                        : DocumentsContract.deleteDocument(resolver, document);
                if (!deleted) throw new IOException("保存目录中的文件未能删除，请重试");
            } catch (SecurityException error) {
                throw new IOException(UNAVAILABLE, error);
            }
        }
        Files.deleteIfExists(file.toPath());
        if (!removeLocation(file).remove(file.getName() + ".name").remove(file.getName() + ".relative").commit()) {
            throw new IOException("文件已删除，保存位置记录未能更新，请刷新后重试");
        }
    }
    static String mime(String name) {
        String lower=name.toLowerCase(Locale.ROOT);
        if(lower.endsWith(".apk"))return "application/vnd.android.package-archive";
        if(lower.endsWith(".jpg")||lower.endsWith(".jpeg"))return "image/jpeg";
        if(lower.endsWith(".png"))return "image/png";
        if(lower.endsWith(".webp"))return "image/webp";
        if(lower.endsWith(".heic"))return "image/heic";
        if(lower.endsWith(".pdf"))return "application/pdf";
        int dot=name.lastIndexOf('.'); String value=dot<0?null:MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot+1).toLowerCase(Locale.ROOT)); return value==null?"application/octet-stream":value; }
    Uri save(File file,String name,LanNode.Transfer task) throws IOException {
        return save(file,name,null,task);
    }
    Uri save(File file,String name,String relativePath,LanNode.Transfer task) throws IOException {
        return save(file,name,relativePath,task,tree());
    }
    Uri save(File file,String name,String relativePath,LanNode.Transfer task,Uri tree) throws IOException {
        checkReceivedFile(file);
        if(!Protocol.safeName(name)) throw new IOException("不安全的文件名");
        if(relativePath!=null&&!Protocol.safeRelativePath(relativePath))throw new IOException("目录结构无效");
        if(file.isFile()&&saved(file)==null&&!locations().edit().putString(file.getName()+".name",name).putString(file.getName()+".relative",relativePath).commit())throw new IOException("接收文件名未能记录，文件保留在应用内");
        discardPending(file);
        if(tree==null)return saveDownload(file,name,relativePath,task);
        ContentResolver resolver=context.getContentResolver(); Uri created=null;String candidate=name;
        String parent = null;
        try {
            check(task);Uri old=existingSaved(file);
            if(old!=null) {
                if(file.isFile()){verify(file,old,task);check(task);Files.delete(file.toPath());}
                return old;
            }
            if(saved(file)!=null)throw new IOException("原保存位置暂时不可读，请恢复目录授权");
            if(!file.isFile())throw new IOException("应用内文件不可用");
            synchronized(creationGate) {
            check(task);
            parent = DocumentsContract.getTreeDocumentId(tree);
            if(relativePath!=null){if(!Protocol.safeRelativePath(relativePath))throw new IOException("目录结构无效");String[] parts=relativePath.split("/");for(int i=0;i<parts.length-1;i++)parent=directory(resolver,tree,parent,parts[i],task);}
            Set<String> names=new HashSet<>(), ids=new HashSet<>();
            Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree,parent);
            try(Cursor cursor=resolver.query(children,new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_DISPLAY_NAME},null,null)) {
                if(cursor==null) throw new IOException("无法读取保存目录，请重新选择文件夹");
                while(cursor.moveToNext()) { check(task); ids.add(cursor.getString(0)); names.add(cursor.getString(1).toLowerCase(Locale.ROOT)); if(ids.size()>10000) throw new IOException("目录文件过多，请选择其他文件夹"); }
            }
            int dot=name.lastIndexOf('.'); String stem=dot>0?name.substring(0,dot):name, extension=dot>0?name.substring(dot):"";
            for(int i=1;names.contains(candidate.toLowerCase(Locale.ROOT));i++) candidate=stem+" ("+i+")"+extension;
            check(task);
            Uri result=DocumentsContract.createDocument(resolver,DocumentsContract.buildDocumentUriUsingTree(tree,parent),mime(name),candidate);
            if(result==null) throw new IOException("无法在所选目录创建文件");
            if(!tree.getAuthority().equals(result.getAuthority())||parent.equals(DocumentsContract.getDocumentId(result))||ids.contains(DocumentsContract.getDocumentId(result))) throw new IOException("文件提供方返回了已有文档，已拒绝覆盖");
            created=result;
            }
            try(InputStream input=new FileInputStream(file); OutputStream output=resolver.openOutputStream(created,"w")) {
                if(output==null) throw new IOException("无法写入所选目录"); byte[] buffer=new byte[65536]; int count;
                while((count=input.read(buffer))!=-1) { check(task); output.write(buffer,0,count); }
            }
            String hash=verify(file,created,task);check(task);
            String key=file.getName();
            synchronized (locations()) {
                if (!locations().edit().putString(key, created.toString()).putString(key + ".tree", tree.toString())
                        .putString(key + ".parent", parent).remove(key + ".path").putLong(key + ".size", file.length())
                        .putString(key + ".name", candidate).putString(key + ".hash", hash)
                        .putString(key + ".revision", UUID.randomUUID().toString()).commit()) throw new IOException("保存位置未能记录");
            }
            check(task);Files.delete(file.toPath());return created;
        } catch(Exception e) {
            boolean cleaned=created==null;
            if(created!=null) {
                try { cleaned=DocumentsContract.deleteDocument(resolver,created); } catch(Exception cleanup) {e.addSuppressed(cleanup);}
                if(created.equals(saved(file)))forget(file);
            }
            throw new IOException((task.isCancelled()?"保存已取消":"保存目录不可用")+"，文件已保存在应用内接收区。"+(cleaned?"":"目标目录可能留下不完整副本。")+" "+e.getMessage(),e);
        }
    }
    private Uri saveDownload(File file,String name,String relativePath,LanNode.Transfer task) throws IOException {
        ContentResolver resolver=context.getContentResolver();Uri created=null;
        String path=DEFAULT_FOLDER+"/";
        if(relativePath!=null&&relativePath.contains("/"))path+=relativePath.substring(0,relativePath.lastIndexOf('/')+1);
        try {
            check(task);Uri old=existingSaved(file);
            if(old!=null) {
                if(file.isFile()){verify(file,old,task);check(task);Files.delete(file.toPath());}
                return old;
            }
            if(saved(file)!=null)throw new IOException("原保存位置暂时不可读，请恢复访问权限");
            if(!file.isFile())throw new IOException("应用内文件不可用");
            ContentValues values=new ContentValues();values.put(MediaStore.MediaColumns.DISPLAY_NAME,name);values.put(MediaStore.MediaColumns.MIME_TYPE,mime(name));
            synchronized(creationGate) {
                if(Build.VERSION.SDK_INT>=29) {
                    values.put(MediaStore.MediaColumns.RELATIVE_PATH,path);values.put(MediaStore.MediaColumns.IS_PENDING,1);
                    created=resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),values);
                } else {
                    if(context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)!=android.content.pm.PackageManager.PERMISSION_GRANTED)
                        throw new IOException("请在设置 → 文件中授予存储权限，或选择保存文件夹");
                    File root=new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),"FeiQ").getCanonicalFile();
                    String relative=path.substring((DEFAULT_FOLDER+"/").length());File folder=new File(root,relative).getCanonicalFile();
                    if(!folder.equals(root)&&!folder.getPath().startsWith(root.getPath()+File.separator))throw new IOException("目录结构越界");
                    if(!folder.isDirectory()&&!folder.mkdirs())throw new IOException("无法创建 "+DEFAULT_FOLDER);
                    int dot=name.lastIndexOf('.');String stem=dot>0?name.substring(0,dot):name,extension=dot>0?name.substring(dot):"";
                    File target=new File(folder,name);int suffix=1;
                    while(!target.createNewFile()){check(task);target=new File(folder,stem+" ("+(suffix++)+")"+extension);}
                    values.put(MediaStore.MediaColumns.DATA,target.getPath());values.put(MediaStore.MediaColumns.DISPLAY_NAME,target.getName());
                    try {created=resolver.insert(MediaStore.Files.getContentUri("external"),values);if(created==null)throw new IOException("无法登记下载文件");}
                    catch(Exception failure){try{Files.delete(target.toPath());}catch(IOException cleanup){failure.addSuppressed(cleanup);}throw failure;}
                }
            }
            if(created==null||!download(created))throw new IOException("无法创建下载文件");
            // 崩溃后由下一次保存清理未提交副本，不能把它当成正式文件或重复下载。
            if(!locations().edit().putString(file.getName()+".pending",created.toString()).commit())throw new IOException("下载保存进度未能记录");
            try(InputStream input=new FileInputStream(file);OutputStream output=resolver.openOutputStream(created,"w")) {
                if(output==null)throw new IOException("无法写入下载文件");byte[] buffer=new byte[65536];int count;
                while((count=input.read(buffer))!=-1){check(task);output.write(buffer,0,count);}
            }
            String hash=verify(file,created,task);check(task);
            if(Build.VERSION.SDK_INT>=29) {
                ContentValues ready=new ContentValues();ready.put(MediaStore.MediaColumns.IS_PENDING,0);
                if(resolver.update(created,ready,null,null)!=1)throw new IOException("无法完成下载文件保存");
            }
            String savedName=name;
            try(Cursor cursor=resolver.query(created,new String[]{MediaStore.MediaColumns.DISPLAY_NAME},null,null)) {
                if(cursor==null||!cursor.moveToFirst())throw new IOException("下载文件位置不可读");
                savedName=cursor.getString(0);
            }
            String key=file.getName();
            synchronized(locations()) {
                if(!locations().edit().putString(key,created.toString()).remove(key+".tree").remove(key+".pending").putString(key+".path",path)
                        .putLong(key+".size",file.length()).putString(key+".name",savedName).putString(key+".hash",hash)
                        .putString(key+".revision",UUID.randomUUID().toString()).commit())throw new IOException("保存位置未能记录");
            }
            check(task);Files.delete(file.toPath());return created;
        } catch(Exception failure) {
            boolean cleaned=created==null;
            if(created!=null&&download(created)) {
                try {cleaned=resolver.delete(created,null,null)>0;}catch(Exception cleanup){failure.addSuppressed(cleanup);}
                if(created.equals(saved(file)))forget(file);
                if(cleaned)locations().edit().remove(file.getName()+".pending").apply();
            }
            throw new IOException((task.isCancelled()?"保存已取消":"无法保存到 "+DEFAULT_FOLDER)+"，完整文件保留在应用内。可在设置 → 文件中迁移或重新保存。"+(cleaned?"":"下载目录可能留下不完整副本。")+" "+failure.getMessage(),failure);
        }
    }
    private void discardPending(File file) throws IOException {
        String value=locations().getString(file.getName()+".pending","");
        if(value.isEmpty())return;
        Uri pending=Uri.parse(value);
        if(!download(pending))throw new IOException("上次下载保存位置无效，文件已保留");
        context.getContentResolver().delete(pending,null,null);
        if(!locations().edit().remove(file.getName()+".pending").commit())throw new IOException("上次下载保存进度未能更新");
    }
    private String verify(File file,Uri destination,LanNode.Transfer task)throws IOException {
        try {
            MessageDigest original=MessageDigest.getInstance("SHA-256"),saved=MessageDigest.getInstance("SHA-256");byte[] buffer=new byte[65536];int count;long size=0;
            try(InputStream input=new FileInputStream(file)) {
                while((count=input.read(buffer))!=-1){check(task);original.update(buffer,0,count);}
            }
            try(InputStream input=context.getContentResolver().openInputStream(destination)) {
                if(input==null)throw new IOException("保存文件不可读");
                while((count=input.read(buffer))!=-1){check(task);size+=count;if(size>file.length())throw new IOException("保存文件长度不一致");saved.update(buffer,0,count);}
            }
            byte[] hash=original.digest();
            if(size!=file.length()||!Arrays.equals(hash,saved.digest()))throw new IOException("保存文件校验不一致");
            return Base64.getEncoder().encodeToString(hash);
        }catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private static String directory(ContentResolver resolver,Uri tree,String parent,String name,LanNode.Transfer task)throws IOException {
        check(task);String found=null;
        try(Cursor children=resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree,parent),new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,DocumentsContract.Document.COLUMN_DISPLAY_NAME,DocumentsContract.Document.COLUMN_MIME_TYPE},null,null)) {
            if(children==null)throw new IOException("目录不可读");int count=0;while(children.moveToNext()){if(++count>10000)throw new IOException("目录文件过多");if(name.equalsIgnoreCase(children.getString(1))){if(!DocumentsContract.Document.MIME_TYPE_DIR.equals(children.getString(2)))throw new IOException("同名文件阻止创建目录");found=children.getString(0);}}
        }
        if(found!=null)return found;Uri created=DocumentsContract.createDocument(resolver,DocumentsContract.buildDocumentUriUsingTree(tree,parent),DocumentsContract.Document.MIME_TYPE_DIR,name);
        if(created==null||!tree.getAuthority().equals(created.getAuthority())||parent.equals(DocumentsContract.getDocumentId(created)))throw new IOException("无法创建接收目录");return DocumentsContract.getDocumentId(created);
    }
    private static void check(LanNode.Transfer task) throws IOException { if(task.isCancelled()||Thread.currentThread().isInterrupted()) throw new IOException("文件任务已取消"); }
}
