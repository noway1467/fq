package org.feiqlight.android.core;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.Map;

public final class QrEncoder {
    public static final int MAX_TEXT_BYTES = 1024;
    private QrEncoder() {}

    // 返回值按 [y][x] 索引，已经包含四模块白色安静区。
    public static boolean[][] encode(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_TEXT_BYTES)
            throw new IllegalArgumentException("二维码内容须为 1–1024 字节的完整 UTF-8 文本。");
        try {
            if (StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text)).remaining() > MAX_TEXT_BYTES)
                throw new IllegalArgumentException("二维码内容超过 1024 字节。");
        } catch (CharacterCodingException error) {
            throw new IllegalArgumentException("二维码内容含有不完整的 Unicode 字符。", error);
        }
        Map<EncodeHintType,Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        hints.put(EncodeHintType.MARGIN, 4);
        try {
            BitMatrix matrix = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints);
            boolean[][] modules = new boolean[matrix.getHeight()][matrix.getWidth()];
            for (int y = 0; y < matrix.getHeight(); y++)
                for (int x = 0; x < matrix.getWidth(); x++) modules[y][x] = matrix.get(x,y);
            return modules;
        } catch (WriterException error) {
            throw new IllegalArgumentException("二维码内容无法编码。", error);
        }
    }
}
