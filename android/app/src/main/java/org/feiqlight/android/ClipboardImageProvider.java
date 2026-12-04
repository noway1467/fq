package org.feiqlight.android;

import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.*;
import java.util.*;
import org.feiqlight.android.core.LanClipboard;

/** Android 图片剪贴板需要可授予单 URI 读取权的副本；与聊天和正式接收文件隔离。 */
public final class ClipboardImageProvider extends ContentProvider {
    static final long LIFETIME=60*60*1000L;
    private static final Object gate=new Object();
    private static File directory(Context context){return new File(context.getCacheDir(),"clipboard-sync");}
    static Uri store(Context context,byte[] png)throws IOException {
        LanClipboard.image(png);
        synchronized(gate) {
            File folder=directory(context);
            if(!folder.isDirectory()&&!folder.mkdirs())throw new IOException("图片剪贴板暂存目录不可用");
            File file=new File(folder,UUID.randomUUID().toString().replace("-","")+".png");
            boolean saved=false;
            try {
                try(FileOutputStream output=new FileOutputStream(file)){output.write(png);}
                cleanup(folder,file);
                saved=true;
                return new Uri.Builder().scheme("content").authority(context.getPackageName()+".clipboard").appendPath(file.getName()).build();
            } finally {if(!saved&&!file.delete()&&file.exists())throw new IOException("图片暂存失败，临时副本未清理");}
        }
    }
    private static void cleanup(File folder,File keep)throws IOException {
        File[] files=folder.listFiles(file->file.getName().matches("[a-f0-9]{32}\\.png"));
        if(files==null)throw new IOException("无法检查图片剪贴板暂存");
        Arrays.sort(files,Comparator.comparingLong(File::lastModified).reversed());
        long total=keep.length();int retained=1;long now=System.currentTimeMillis();
        for(File file:files) {
            if(file.equals(keep))continue;
            if(now-file.lastModified()>LIFETIME||retained>=4||total+file.length()>4L*LanClipboard.MAX_IMAGE_BYTES) {
                if(!file.delete()&&file.exists())throw new IOException("旧图片剪贴板副本未清理");
            } else {total+=file.length();retained++;}
        }
    }
    static void discard(Context context,Uri uri)throws IOException {
        File file=resolve(context,uri);
        if(!file.delete()&&file.exists())throw new IOException("图片剪贴板副本未清理");
    }
    private static File resolve(Context context,Uri uri)throws IOException {
        if(!"content".equals(uri.getScheme())||!(context.getPackageName()+".clipboard").equals(uri.getAuthority())||uri.getPathSegments().size()!=1||!uri.getLastPathSegment().matches("[a-f0-9]{32}\\.png"))
            throw new FileNotFoundException("无效的图片剪贴板地址");
        File folder=directory(context).getCanonicalFile(),file=new File(folder,uri.getLastPathSegment()).getCanonicalFile();
        if(!folder.equals(file.getParentFile()))throw new FileNotFoundException("图片剪贴板地址越界");
        return file;
    }
    private File file(Uri uri)throws FileNotFoundException {
        try {
            File file=resolve(getContext(),uri);
            if(!file.isFile()||file.length()<45||file.length()>LanClipboard.MAX_IMAGE_BYTES||System.currentTimeMillis()-file.lastModified()>LIFETIME)throw new FileNotFoundException("图片剪贴板已过期，请重新复制");
            return file;
        } catch(IOException unavailable){throw new FileNotFoundException(unavailable.getMessage());}
    }
    @Override public boolean onCreate(){return true;}
    @Override public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException {
        if(!"r".equals(mode))throw new FileNotFoundException("图片剪贴板仅允许读取");
        return ParcelFileDescriptor.open(file(uri),ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public String getType(Uri uri){try{file(uri);return "image/png";}catch(FileNotFoundException unavailable){return null;}}
    @Override public Cursor query(Uri uri,String[] projection,String selection,String[] args,String sort) {
        try {
            File file=file(uri);String[] columns=projection==null?new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE}:projection;
            MatrixCursor cursor=new MatrixCursor(columns);Object[] values=new Object[columns.length];
            for(int i=0;i<columns.length;i++)if(OpenableColumns.DISPLAY_NAME.equals(columns[i]))values[i]="剪贴板图片.png";else if(OpenableColumns.SIZE.equals(columns[i]))values[i]=file.length();
            cursor.addRow(values);return cursor;
        } catch(FileNotFoundException unavailable){return null;}
    }
    @Override public Uri insert(Uri uri,ContentValues values){throw new UnsupportedOperationException("只读");}
    @Override public int delete(Uri uri,String selection,String[] args){throw new UnsupportedOperationException("只读");}
    @Override public int update(Uri uri,ContentValues values,String selection,String[] args){throw new UnsupportedOperationException("只读");}
}
