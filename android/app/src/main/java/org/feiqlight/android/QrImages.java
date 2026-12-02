package org.feiqlight.android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import java.io.IOException;
import java.io.InputStream;
import org.feiqlight.android.core.QrDecoder;
import org.feiqlight.android.core.QrEncoder;

final class QrImages {
    private QrImages() {}

    static Bitmap create(String text, int maxPixels) {
        if (maxPixels < 64 || maxPixels > 2048) throw new IllegalArgumentException("二维码显示尺寸须为 64–2048 像素。");
        boolean[][] modules = QrEncoder.encode(text);
        int scale = maxPixels / modules.length;
        if (scale == 0) throw new IllegalArgumentException("显示区域太小，无法清晰绘制二维码。");
        int width = modules.length * scale;
        Bitmap bitmap = Bitmap.createBitmap(width,width,Bitmap.Config.ARGB_8888);
        int[] row = new int[width];
        for (int y = 0; y < width; y++) {
            for (int x = 0; x < width; x++) row[x] = modules[y/scale][x/scale] ? 0xff000000 : 0xffffffff;
            bitmap.setPixels(row,0,width,0,y,width,1);
        }
        return bitmap;
    }

    static String decode(Bitmap image) {
        if ((long)image.getWidth()*image.getHeight() > QrDecoder.MAX_PIXELS)
            throw new IllegalArgumentException("二维码图片不能超过 1600 万像素。");
        int width = image.getWidth(), height = image.getHeight();
        byte[] gray = new byte[width*height];
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            image.getPixels(row,0,width,0,y,width,1);
            for (int x = 0; x < width; x++) {
                int color = row[x], alpha = color >>> 24;
                int luminance = (((color>>16)&255)+2*((color>>8)&255)+(color&255))/4;
                gray[y*width+x] = (byte)((luminance*alpha+255*(255-alpha))/255);
            }
        }
        return QrDecoder.decode(gray,width,height);
    }

    // 必须在后台调用。先读尺寸，再下采样，避免相册大图占满内存。
    static String decode(Context context, Uri uri) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("无法读取所选图片。");
            BitmapFactory.decodeStream(input,null,options);
        }
        if (options.outWidth <= 0 || options.outHeight <= 0 || (long)options.outWidth*options.outHeight > 100_000_000)
            throw new IOException("图片格式不支持或尺寸过大，请选择二维码截图。");
        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while (Math.max(options.outWidth,options.outHeight)/options.inSampleSize > 2048) options.inSampleSize *= 2;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bitmap;
        try (InputStream input = context.getContentResolver().openInputStream(uri)) {
            if (input == null) throw new IOException("无法读取所选图片。");
            bitmap = BitmapFactory.decodeStream(input,null,options);
        }
        if (bitmap == null) throw new IOException("无法解码所选图片，请换一张二维码截图。");
        try { return decode(bitmap); }
        finally { bitmap.recycle(); }
    }
}
