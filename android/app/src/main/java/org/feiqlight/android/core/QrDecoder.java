package org.feiqlight.android.core;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import java.nio.ByteBuffer;
import java.util.EnumMap;
import java.util.Map;

public final class QrDecoder {
    public static final int MAX_PIXELS = 4096 * 4096;
    private QrDecoder() {}

    // 只识别文字，不打开 URI、不建立信任；调用方仍须完整验证连接串。
    public static String decode(byte[] gray, int width, int height) {
        if (gray == null || width <= 0 || height <= 0 || (long)width * height > MAX_PIXELS || (long)width * height != gray.length)
            throw new IllegalArgumentException("二维码灰度图尺寸不正确。");
        LuminanceSource source = new PlanarYUVLuminanceSource(gray,width,height,0,0,width,height,false);
        Map<DecodeHintType,Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.TRY_HARDER,true);
        QRCodeReader reader = new QRCodeReader();
        for (int inversion = 0; inversion < 2; inversion++) {
            try {
                return reader.decode(new BinaryBitmap(new HybridBinarizer(source)),hints).getText();
            } catch (ReaderException absent) {
                // 普通相机帧多数没有二维码，识别失败是正常结果。
                source = source.invert();
            }
        }
        return null;
    }

    public static byte[] copyLuminance(ByteBuffer plane, int width, int height, int rowStride, int pixelStride) {
        if (plane == null || width <= 0 || height <= 0 || (long)width * height > MAX_PIXELS || pixelStride <= 0 ||
                rowStride < (long)(width - 1) * pixelStride + 1 ||
                (long)(height - 1) * rowStride + (long)(width - 1) * pixelStride >= plane.remaining())
            throw new IllegalArgumentException("相机亮度平面的尺寸或步长不正确。");
        byte[] gray = new byte[width * height];
        int origin = plane.position();
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++) gray[y * width + x] = plane.get(origin + y * rowStride + x * pixelStride);
        return gray;
    }
}
