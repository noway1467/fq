package org.feiqlight.android;

import android.content.*;
import android.content.pm.ProviderInfo;
import android.database.*;
import android.net.Uri;
import android.os.*;
import android.provider.*;
import org.feiqlight.android.core.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.shadows.ShadowContentResolver;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
public final class DownloadStorageTest {
    private static final Uri TREE=Uri.parse("content://feiq.documents/tree/root");
    private static final int FLAGS=Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION;

    public static final class Media extends ContentProvider {
        final Map<Uri,File> files=new LinkedHashMap<>();
        final Map<Uri,ContentValues> rows=new LinkedHashMap<>();
        boolean failOpen,corruptRead,deny;
        String failName;
        LanNode.Transfer cancelOnPublish;
        int sequence;
        @Override public boolean onCreate(){return true;}
        @Override public synchronized Uri insert(Uri collection,ContentValues values) {
            if(deny)throw new SecurityException("下载目录不可访问");
            try {
                ContentValues row=new ContentValues(values);
                String legacy=row.getAsString(MediaStore.MediaColumns.DATA);
                File file;
                if(legacy!=null)file=new File(legacy);
                else {
                    File directory=new File(getContext().getCacheDir(),"media/"+row.getAsString(MediaStore.MediaColumns.RELATIVE_PATH));
                    if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException("无法创建测试目录");
                    String name=row.getAsString(MediaStore.MediaColumns.DISPLAY_NAME);
                    int dot=name.lastIndexOf('.');String stem=dot>0?name.substring(0,dot):name,extension=dot>0?name.substring(dot):"";
                    file=new File(directory,name);int suffix=1;
                    while(!file.createNewFile())file=new File(directory,stem+" ("+(suffix++)+")"+extension);
                }
                row.put(MediaStore.MediaColumns.DISPLAY_NAME,file.getName());
                Uri uri=ContentUris.withAppendedId(collection,++sequence);
                row.put(MediaStore.MediaColumns._ID,sequence);files.put(uri,file);rows.put(uri,row);return uri;
            }catch(IOException error){throw new IllegalStateException(error);}
        }
        @Override public synchronized Cursor query(Uri uri,String[] projection,String selection,String[] args,String sort) {
            if(deny)throw new SecurityException("下载目录不可访问");
            String[] columns=projection==null?new String[]{MediaStore.MediaColumns._ID}:projection;
            MatrixCursor cursor=new MatrixCursor(columns);File file=files.get(uri);
            if(file==null||!file.isFile())return cursor;
            Object[] values=new Object[columns.length];
            for(int i=0;i<columns.length;i++) {
                if(columns[i].equals(MediaStore.MediaColumns.SIZE))values[i]=file.length();
                else if(columns[i].equals(MediaStore.MediaColumns.DATE_MODIFIED))values[i]=file.lastModified()/1000;
                else values[i]=rows.get(uri).get(columns[i]);
            }
            cursor.addRow(values);return cursor;
        }
        @Override public synchronized int update(Uri uri,ContentValues values,String selection,String[] args) {
            if(!rows.containsKey(uri))return 0;
            rows.get(uri).putAll(values);if(cancelOnPublish!=null)cancelOnPublish.close();return 1;
        }
        @Override public synchronized int delete(Uri uri,String selection,String[] args) {
            if(deny)throw new SecurityException("下载目录不可访问");
            File file=files.remove(uri);rows.remove(uri);
            if(file==null)return 0;
            try{Files.deleteIfExists(file.toPath());return 1;}catch(IOException error){throw new IllegalStateException(error);}
        }
        @Override public String getType(Uri uri){return "application/octet-stream";}
        @Override public ParcelFileDescriptor openFile(Uri uri,String mode) throws FileNotFoundException {
            if(failOpen||!files.containsKey(uri)||files.get(uri).getName().equals(failName))throw new FileNotFoundException("模拟写入失败");
            File file=files.get(uri);
            if(corruptRead&&mode.equals("r"))try {
                byte[] bytes=Files.readAllBytes(file.toPath());if(bytes.length>0)bytes[0]^=1;Files.write(file.toPath(),bytes);
            }catch(IOException error){throw new FileNotFoundException(error.getMessage());}
            return ParcelFileDescriptor.open(file,ParcelFileDescriptor.parseMode(mode));
        }
    }
    static Media provider(Context context) {
        Media media=new Media();ProviderInfo info=new ProviderInfo();info.authority="media";info.exported=true;
        media.attachInfo(context,info);ShadowContentResolver.registerProviderInternal("media",media);return media;
    }
    private static final class QueryFailures extends ContentProvider {
        final FileFeaturesTest.Docs documents;
        final Uri target;
        RuntimeException failure;
        String incomplete;

        QueryFailures(Context context, FileFeaturesTest.Docs documents, Uri target) {
            this.documents = documents;
            this.target = target;
            ProviderInfo info = new ProviderInfo();
            info.authority = "feiq.documents";
            info.exported = true;
            attachInfo(context, info);
            ShadowContentResolver.registerProviderInternal(info.authority, this);
        }

        @Override public boolean onCreate() { return true; }
        @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
            if (target.equals(uri) && failure != null) throw failure;
            Cursor cursor = documents.query(uri, columns, Bundle.EMPTY, null);
            if (incomplete != null && "children".equals(uri.getLastPathSegment())) {
                Bundle extras = new Bundle();
                if (DocumentsContract.EXTRA_LOADING.equals(incomplete)) extras.putBoolean(incomplete, true);
                else extras.putString(incomplete, "目录尚不可读");
                cursor.setExtras(extras);
            }
            return cursor;
        }
        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            return documents.openFile(uri, mode);
        }
        @Override public String getType(Uri uri) { return documents.getType(uri); }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String where, String[] args) {
            throw new UnsupportedOperationException();
        }
        @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
    }
    private static File source(Context context,String content)throws IOException {
        File directory=new File(context.getFilesDir(),"received");assertTrue(directory.isDirectory()||directory.mkdirs());
        File file=new File(directory,SharedFiles.random(32));Files.write(file.toPath(),content.getBytes(StandardCharsets.UTF_8));return file;
    }
    private static IOException fails(Callable<?> operation)throws Exception {
        try{operation.call();fail("保存必须报告失败");return null;}catch(IOException expected){return expected;}
    }
    @Test public void defaultDownloadsPersistAndSameNamesNeverOverwrite()throws Exception {
        Context context=RuntimeEnvironment.getApplication();Media media=provider(context);ReceivedStorage storage=new ReceivedStorage(context);
        assertNull(storage.tree());assertEquals("Download/FeiQ",storage.folderLabel());
        File first=source(context,"第一个文件"),second=source(context,"第二个文件");
        Uri one=storage.save(first,"报告 中文 English.txt",new LanNode.Transfer());
        Uri two=storage.save(second,"报告 中文 English.txt","资料/报告 中文 English.txt",new LanNode.Transfer());
        File third=source(context,"同名的新内容");Uri three=storage.save(third,"报告 中文 English.txt",new LanNode.Transfer());
        assertFalse(first.exists());assertFalse(second.exists());assertFalse(third.exists());assertNotEquals(one,three);
        assertEquals("报告 中文 English (1).txt",media.rows.get(three).getAsString(MediaStore.MediaColumns.DISPLAY_NAME));
        assertEquals("Download/FeiQ/资料/",media.rows.get(two).getAsString(MediaStore.MediaColumns.RELATIVE_PATH));
        assertEquals("第一个文件",new String(Files.readAllBytes(media.files.get(one).toPath()),StandardCharsets.UTF_8));
        assertEquals(Integer.valueOf(0),media.rows.get(one).getAsInteger(MediaStore.MediaColumns.IS_PENDING));
        ReceivedStorage restored=new ReceivedStorage(context);assertEquals(one,restored.existingSaved(first));
        assertEquals(one,restored.save(first,"报告 中文 English.txt",new LanNode.Transfer()));assertEquals(3,media.files.size());
        assertFalse(storage.settings().contains(ReceivedStorage.TREE));assertEquals(media.files.get(one).length(),restored.bytes(first));
    }
    @Test public void selectedFolderAndHistoricalLocationsRemainUnchanged()throws Exception {
        Context context=RuntimeEnvironment.getApplication();Media media=provider(context);FileFeaturesTest.Docs docs=FileFeaturesTest.provider(context);
        ReceivedStorage storage=new ReceivedStorage(context);File old=source(context,"旧下载文件");Uri downloaded=storage.save(old,"旧.txt",new LanNode.Transfer());
        storage.choose(TREE, FLAGS);
        File custom = source(context, "自选目录文件");
        Uri saved = storage.save(custom, "自选.txt", "旧目录/自选.txt", new LanNode.Transfer());
        assertEquals(TREE,new ReceivedStorage(context).tree());assertEquals("feiq.documents",saved.getAuthority());assertEquals(1,media.files.size());
        assertEquals(downloaded,storage.save(old,"旧.txt",new LanNode.Transfer()));assertEquals(1,docs.files.size());
        storage.useDefault();assertEquals(saved,storage.save(custom,"自选.txt",new LanNode.Transfer()));assertEquals(saved,storage.existingSaved(custom));
        String id = DocumentsContract.getDocumentId(saved);
        File external = docs.files.remove(id);
        docs.missingResponse = 2;
        context.getSharedPreferences("received_locations", 0).edit().remove(custom.getName() + ".parent").commit();
        assertNull(storage.existingSaved(custom));
        assertEquals(0, storage.bytes(custom));
        fails(() -> { storage.delete(custom); return null; });
        assertEquals(saved, storage.saved(custom));
        assertTrue(external.isFile());
        docs.files.put(id, external);
        assertEquals(saved, new ReceivedStorage(context).existingSaved(custom));
        docs.deleteDocument(id);
        assertNull(storage.existingSaved(custom));
        assertNull(storage.saved(custom));
    }
    @Test public void deletedSubdirectoriesClearCurrentAndLegacyLocationsOnlyAfterCompleteQuery() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        for (boolean legacy : new boolean[]{false, true}) {
            FileFeaturesTest.Docs docs = FileFeaturesTest.provider(context);
            ReceivedStorage storage = new ReceivedStorage(context);
            storage.choose(TREE, FLAGS);
            File local = source(context, "删除子目录后的文件");
            Uri saved = storage.save(local, "报告.txt", "父目录/子目录/报告.txt", new LanNode.Transfer());
            String id = DocumentsContract.getDocumentId(saved);
            String parent = docs.parents.get(id);
            if (legacy) {
                assertTrue(context.getSharedPreferences("received_locations", 0).edit()
                        .remove(local.getName() + ".parent").commit());
            }
            docs.deleteDocument(id);
            docs.deleteDocument(parent);
            docs.missingResponse = 3;
            QueryFailures provider = new QueryFailures(context, docs, saved);
            provider.failure = new RuntimeException(new FileNotFoundException("文件已删除"));
            for (String incomplete : new String[]{DocumentsContract.EXTRA_LOADING, DocumentsContract.EXTRA_ERROR}) {
                provider.incomplete = incomplete;
                assertNull(storage.existingSaved(local));
                assertEquals("目录查询未完成时丢了原位置", saved, storage.saved(local));
            }
            provider.incomplete = null;
            docs.deny = true;
            assertNull(storage.existingSaved(local));
            assertEquals("撤权时丢了原位置", saved, storage.saved(local));
            docs.deny = false;
            assertNull(storage.existingSaved(local));
            assertNull("已删除子目录仍保留失效位置", storage.saved(local));
            assertEquals("父目录/子目录/报告.txt", storage.relativePath(local));
        }
    }
    @Test public void outgoingQueryExceptionsStillRecheckDescriptorAndReadPermission() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        FileFeaturesTest.Docs docs = FileFeaturesTest.provider(context);
        String id = docs.createDocument("root", "text/plain", "单文件.txt");
        Uri uri = DocumentsContract.buildDocumentUri("feiq.documents", id);
        context.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        LanNode.Message message = new LanNode.Message();
        message.files.add(new Protocol.Attachment(0, "单文件.txt", 1, 1));
        message.localPaths.add("uri:" + uri);
        ReceivedStorage storage = new ReceivedStorage(context);
        File original = docs.files.get(id);
        QueryFailures provider = new QueryFailures(context, docs, uri);
        for (RuntimeException failure : new RuntimeException[]{
                new IllegalArgumentException("文件已删除"),
                new RuntimeException(new FileNotFoundException("文件已删除"))}) {
            provider.failure = failure;
            assertEquals(ReceivedStorage.SourceState.AVAILABLE, storage.outgoingState(message, 0));
            docs.files.remove(id);
            assertEquals(ReceivedStorage.SourceState.MISSING, storage.outgoingState(message, 0));
            context.getContentResolver().releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            assertEquals(ReceivedStorage.SourceState.UNAVAILABLE, storage.outgoingState(message, 0));
            context.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            docs.files.put(id, original);
        }
        provider.failure = new IllegalStateException("提供方暂时离线");
        assertEquals(ReceivedStorage.SourceState.UNAVAILABLE, storage.outgoingState(message, 0));
    }
    @Test public void failedWriteCorruptionAndCancellationKeepFullPrivateFile()throws Exception {
        Context context=RuntimeEnvironment.getApplication();Media media=provider(context);ReceivedStorage storage=new ReceivedStorage(context);
        File file=source(context,"完整文件内容");byte[] expected=Files.readAllBytes(file.toPath());
        media.failOpen=true;assertTrue(fails(()->storage.save(file,"保留.txt",new LanNode.Transfer())).getMessage().contains("完整文件保留"));
        media.failOpen=false;media.corruptRead=true;fails(()->storage.save(file,"保留.txt",new LanNode.Transfer()));
        media.corruptRead=false;media.cancelOnPublish=new LanNode.Transfer();fails(()->storage.save(file,"保留.txt",media.cancelOnPublish));
        assertArrayEquals(expected,Files.readAllBytes(file.toPath()));assertTrue(media.files.isEmpty());assertNull(storage.saved(file));
        assertEquals("保留.txt",storage.originalName(file));assertFalse(context.getSharedPreferences("received_locations",0).contains(file.getName()+".pending"));
        media.cancelOnPublish=null;assertNotNull(storage.save(file,"保留.txt",new LanNode.Transfer()));assertFalse(file.exists());
    }
    @Test public void interruptedPendingSaveIsRemovedBeforeRetry()throws Exception {
        Context context=RuntimeEnvironment.getApplication();Media media=provider(context);ReceivedStorage storage=new ReceivedStorage(context);File file=source(context,"恢复后的完整内容");
        ContentValues values=new ContentValues();values.put(MediaStore.MediaColumns.DISPLAY_NAME,"恢复.txt");values.put(MediaStore.MediaColumns.RELATIVE_PATH,"Download/FeiQ/");values.put(MediaStore.MediaColumns.IS_PENDING,1);
        Uri pending=media.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),values);
        context.getSharedPreferences("received_locations",0).edit().putString(file.getName()+".pending",pending.toString()).commit();
        assertEquals(Collections.singletonList(file),storage.receivedFiles());
        Uri saved=storage.save(file,"恢复.txt",new LanNode.Transfer());assertFalse(media.files.containsKey(pending));assertEquals(1,media.files.size());
        assertEquals("恢复后的完整内容",new String(Files.readAllBytes(media.files.get(saved).toPath()),StandardCharsets.UTF_8));
    }
    @Test public void cleaningDownloadsPreservesModifiedAndUnregisteredFiles()throws Exception {
        Context context=RuntimeEnvironment.getApplication();Media media=provider(context);ReceivedStorage storage=new ReceivedStorage(context);
        File keep=source(context,"原始内容"),remove=source(context,"需要清理"),other=source(context,"用户文件");
        Uri modified=storage.save(keep,"保留.txt",new LanNode.Transfer()),deleted=storage.save(remove,"清理.txt",new LanNode.Transfer());
        ContentValues values=new ContentValues();values.put(MediaStore.MediaColumns.DISPLAY_NAME,"用户.txt");values.put(MediaStore.MediaColumns.RELATIVE_PATH,"Download/FeiQ/");Uri foreign=media.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),values);
        String old=storage.cleanupVersion(keep);Files.write(media.files.get(modified).toPath(),"已修改的文件".getBytes(StandardCharsets.UTF_8));
        assertFalse(storage.deleteReviewed(keep,old,new LanNode.Transfer()));assertTrue(storage.deleteReviewed(remove,storage.cleanupVersion(remove),new LanNode.Transfer()));
        assertTrue(media.files.containsKey(modified));assertFalse(media.files.containsKey(deleted));assertTrue(media.files.containsKey(foreign));assertTrue(other.isFile());
        media.deny=true;assertNull(storage.existingSaved(keep));assertEquals(modified,storage.saved(keep));media.deny=false;assertEquals(modified,storage.existingSaved(keep));
    }
    @Test @Config(sdk={26,28}) public void olderAndroidRequiresGrantAndPublishesDownloads()throws Exception {
        Context context=RuntimeEnvironment.getApplication();Media media=provider(context);ReceivedStorage storage=new ReceivedStorage(context);File file=source(context,"旧系统文件");
        shadowOf((android.app.Application)context).denyPermissions(android.Manifest.permission.WRITE_EXTERNAL_STORAGE);
        assertTrue(fails(()->storage.save(file,"旧系统.txt",new LanNode.Transfer())).getMessage().contains("存储权限"));assertTrue(file.isFile());assertTrue(media.files.isEmpty());
        shadowOf((android.app.Application)context).grantPermissions(android.Manifest.permission.READ_EXTERNAL_STORAGE,android.Manifest.permission.WRITE_EXTERNAL_STORAGE);
        Uri saved=storage.save(file,"旧系统.txt",new LanNode.Transfer());assertEquals("file",saved.getPathSegments().get(1));assertFalse(file.exists());
        assertTrue(media.files.get(saved).getPath().replace('\\','/').endsWith("/Download/FeiQ/旧系统.txt"));storage.delete(file);assertTrue(media.files.isEmpty());
    }
    @Test public void explicitMigrationKeepsHistoryGuestNamesAndPartials()throws Exception {
        Context context=RuntimeEnvironment.getApplication();context.getSharedPreferences("settings",0).edit().putBoolean("connection_enabled",false).putBoolean("auto_connect",false).commit();
        Media media=provider(context);ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        try {
            ExecutorService io=(ExecutorService)field(service,"io");io.submit(()->{}).get(5,TimeUnit.SECONDS);
            LanNode.Peer peer=new LanNode.Peer(LanNode.endpoint("127.0.0.1:31234"),"migration","host","迁移测试","");
            Protocol.Attachment attachment=new Protocol.Attachment(0,"聊天文件.txt",12,0);LanNode.Message message=new LanNode.Message();message.number=9;message.text="保留的聊天";message.files=Collections.singletonList(attachment);message.state="已保存";
            ChatStore store=(ChatStore)field(service,"store");io.submit(()->store.message(peer,message,false,false)).get(5,TimeUnit.SECONDS);
            File chat=service.receivedFile(peer.id(),9,attachment);Files.write(chat.toPath(),"聊天文件".getBytes(StandardCharsets.UTF_8));
            File guest=source(service,"访客文件"),partial=new File(chat.getParentFile(),"unfinished.part");Files.write(partial.toPath(),new byte[]{1,2,3});
            service.getSharedPreferences("guest_received",0).edit().putString(guest.getName(),"访客.txt").commit();
            assertTrue(chat.exists());assertTrue(guest.exists());assertTrue(media.files.isEmpty());
            List<ChatService.Usage> result=new ArrayList<>();service.migrateReceivedFiles(result::add);
            for(int i=0;i<400&&result.isEmpty();i++){shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25));Thread.sleep(10);}
            assertEquals(1,result.size());assertEquals(2,result.get(0).files);assertFalse(chat.exists());assertFalse(guest.exists());assertTrue(partial.exists());
            assertEquals("保留的聊天",io.submit(()->store.findMessage(peer.id(),9,false).text).get());
            assertEquals("访客.txt",service.getSharedPreferences("guest_received",0).getString(guest.getName(),""));
            assertNotNull(new ReceivedStorage(service).existingSaved(chat));assertNull(new ReceivedStorage(service).tree());
        }finally{controller.destroy();}
    }
    private static Object field(Object target,String name)throws Exception {Field field=target.getClass().getDeclaredField(name);field.setAccessible(true);return field.get(target);}
    @Test public void partiallyFailedMigrationUpdatesAlreadySavedFileActions()throws Exception {
        Context context=RuntimeEnvironment.getApplication();context.getSharedPreferences("settings",0).edit().putBoolean("connection_enabled",false).putBoolean("auto_connect",false).commit();
        Media media=provider(context);ServiceController<ChatService> controller=Robolectric.buildService(ChatService.class).create();ChatService service=controller.get();
        try {
            ((ExecutorService)field(service,"io")).submit(()->{}).get(5,TimeUnit.SECONDS);
            File first=source(service,"已经迁移"),second=source(service,"必须保留");
            ChatService.FileProgress progress=new ChatService.FileProgress(100,"已保存",null);
            progress.openUri=ReceivedFileProvider.uri(service,first,"成功.txt");service.fileProgress.put("migration-first",progress);
            Map<File,Protocol.Attachment> files=new LinkedHashMap<>();files.put(first,new Protocol.Attachment(0,"成功.txt",first.length(),0));files.put(second,new Protocol.Attachment(0,"失败.txt",second.length(),0));
            media.failName="失败.txt";List<String> errors=new ArrayList<>();service.observe(new ChatService.Observer(){public void changed(){}public void error(String text){errors.add(text);}});
            service.saveReceivedFiles(files,result->fail("部分失败不能报告全部完成"));
            ((ExecutorService)field(service,"transferWorker")).submit(()->{}).get(5,TimeUnit.SECONDS);shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
            assertFalse(first.exists());assertTrue(second.isFile());assertFalse(errors.isEmpty());
            assertEquals(service.storage.existingSaved(first),progress.openUri);assertEquals("media",progress.openUri.getAuthority());
            assertEquals("已经迁移",new String(Files.readAllBytes(media.files.get(progress.openUri).toPath()),StandardCharsets.UTF_8));
        }finally{controller.destroy();}
    }
}
