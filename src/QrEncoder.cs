using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Text;
using FeiqLight.ThirdParty.ZXing;
using FeiqLight.ThirdParty.ZXing.QrCode;
using FeiqLight.ThirdParty.ZXing.QrCode.Internal;

namespace FeiqLight
{
    internal static class QrEncoder
    {
        internal const int MaxTextBytes = 1024;

        // 返回值按 [y,x] 索引，已经包含四模块白色安静区。
        internal static bool[,] Encode(string text)
        {
            if (String.IsNullOrEmpty(text) || text.Length > MaxTextBytes ||
                new UTF8Encoding(false, true).GetByteCount(text) > MaxTextBytes)
                throw new ArgumentException("二维码内容须为 1–1024 字节的完整 UTF-8 文本。", "text");
            var hints = new Dictionary<EncodeHintType, object> {
                { EncodeHintType.CHARACTER_SET, "UTF-8" },
                { EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M },
                { EncodeHintType.MARGIN, 4 }
            };
            var matrix = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, hints);
            var modules = new bool[matrix.Height, matrix.Width];
            for (int y = 0; y < matrix.Height; y++)
                for (int x = 0; x < matrix.Width; x++) modules[y, x] = matrix[x, y];
            return modules;
        }

        internal static Bitmap CreateBitmap(string text, int maxPixels)
        {
            if (maxPixels < 64 || maxPixels > 2048) throw new ArgumentOutOfRangeException("maxPixels");
            bool[,] modules = Encode(text);
            int size = modules.GetLength(0), scale = maxPixels / size;
            if (scale == 0) throw new ArgumentException("显示区域太小，无法清晰绘制二维码。", "maxPixels");
            int width = size * scale;
            var bitmap = new Bitmap(width, width, PixelFormat.Format32bppArgb);
            try
            {
                var row = new int[width];
                BitmapData data = bitmap.LockBits(new Rectangle(0, 0, width, width), ImageLockMode.WriteOnly, PixelFormat.Format32bppArgb);
                try
                {
                    for (int y = 0; y < width; y++)
                    {
                        for (int x = 0; x < width; x++) row[x] = modules[y / scale, x / scale] ? Color.Black.ToArgb() : Color.White.ToArgb();
                        Marshal.Copy(row, 0, IntPtr.Add(data.Scan0, y * data.Stride), width);
                    }
                }
                finally { bitmap.UnlockBits(data); }
                return bitmap;
            }
            catch { bitmap.Dispose(); throw; }
        }
    }
}
