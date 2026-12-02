using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using FeiqLight.ThirdParty.ZXing;
using FeiqLight.ThirdParty.ZXing.Common;
using FeiqLight.ThirdParty.ZXing.QrCode;

namespace FeiqLight
{
    internal static class QrDecoder
    {
        internal const int MaxPixels = 4096 * 4096;

        // 只识别文字，不打开 URI、不建立信任；调用方仍须完整验证连接串。
        internal static string Decode(Bitmap image)
        {
            if (image == null) throw new ArgumentNullException("image");
            if ((long)image.Width * image.Height > MaxPixels) throw new ArgumentException("二维码图片不能超过 1600 万像素。", "image");
            using (var opaque = new Bitmap(image.Width, image.Height, PixelFormat.Format32bppArgb))
            {
                using (Graphics graphics = Graphics.FromImage(opaque))
                {
                    graphics.Clear(Color.White);
                    graphics.DrawImageUnscaled(image, 0, 0);
                }
                byte[] gray = new byte[opaque.Width * opaque.Height];
                int[] row = new int[opaque.Width];
                BitmapData data = opaque.LockBits(new Rectangle(0, 0, opaque.Width, opaque.Height), ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
                try
                {
                    for (int y = 0; y < opaque.Height; y++)
                    {
                        Marshal.Copy(IntPtr.Add(data.Scan0, y * data.Stride), row, 0, row.Length);
                        for (int x = 0; x < row.Length; x++)
                        {
                            int pixel = row[x];
                            gray[y * row.Length + x] = (byte)((((pixel >> 16) & 255) + 2 * ((pixel >> 8) & 255) + (pixel & 255)) / 4);
                        }
                    }
                }
                finally { opaque.UnlockBits(data); }
                return Decode(gray, opaque.Width, opaque.Height);
            }
        }

        internal static string Decode(byte[] gray, int width, int height)
        {
            if (gray == null || width <= 0 || height <= 0 || (long)width * height > MaxPixels || (long)width * height != gray.Length)
                throw new ArgumentException("二维码灰度图尺寸不正确。");
            var source = new RGBLuminanceSource(gray, width, height, RGBLuminanceSource.BitmapFormat.Gray8);
            var hints = new Dictionary<DecodeHintType, object> { { DecodeHintType.TRY_HARDER, true } };
            var reader = new QRCodeReader();
            Result result = reader.decode(new BinaryBitmap(new HybridBinarizer(source)), hints);
            if (result == null) result = reader.decode(new BinaryBitmap(new HybridBinarizer(source.invert())), hints);
            return result == null ? null : result.Text;
        }
    }
}
