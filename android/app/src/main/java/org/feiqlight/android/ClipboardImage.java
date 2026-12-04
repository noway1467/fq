package org.feiqlight.android;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import java.io.*;
import org.feiqlight.android.core.LanClipboard;

/** 先限制来源字节与解码尺寸，再将系统支持的静态图片规范为 PNG。 */
final class ClipboardImage {
    private ClipboardImage() { }
    static byte[] read(ContentResolver resolver,Uri uri)throws IOException {
        if(!"content".equals(uri.getScheme()))throw new IOException("剪贴板图片须使用已授权的内容地址");
        String type=resolver.getType(uri);
        if(type==null||!type.startsWith("image/"))throw new IOException("剪贴板内容不是可读取的图片");
        try(InputStream input=resolver.openInputStream(uri)) {
            if(input==null)throw new IOException("剪贴板图片不可读取，请重新复制");
            return read(input);
        }
    }
    static byte[] read(InputStream input)throws IOException {
        ByteArrayOutputStream output=new ByteArrayOutputStream();byte[] buffer=new byte[32768];int count;
        while((count=input.read(buffer))!=-1) {
            if(output.size()+count>LanClipboard.MAX_IMAGE_BYTES)throw new IOException("剪贴板图片超过 8 MiB，请用文件传输");
            output.write(buffer,0,count);
        }
        return normalize(output.toByteArray());
    }
    static byte[] normalize(byte[] source)throws IOException {
        if(source.length==0||source.length>LanClipboard.MAX_IMAGE_BYTES)throw new IOException("剪贴板图片超过限制或为空");
        BitmapFactory.Options bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;
        BitmapFactory.decodeByteArray(source,0,source.length,bounds);
        LanClipboard.imageDimensions(bounds.outWidth,bounds.outHeight);
        Bitmap image=BitmapFactory.decodeByteArray(source,0,source.length);
        if(image==null)throw new IOException("剪贴板图片无法解码，请重新复制");
        try {
            if("image/png".equals(bounds.outMimeType))return LanClipboard.image(source);
            if("image/jpeg".equals(bounds.outMimeType)) {
                int orientation=new android.media.ExifInterface(new ByteArrayInputStream(source)).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,1);
                image=MediaPreview.upright(image,orientation);
            }
            ByteArrayOutputStream encoded=new ByteArrayOutputStream();
            if(!image.compress(Bitmap.CompressFormat.PNG,100,encoded))throw new IOException("剪贴板图片无法转换为 PNG");
            return LanClipboard.image(encoded.toByteArray());
        } finally {image.recycle();}
    }
}
