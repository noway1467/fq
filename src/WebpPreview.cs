using System;
using System.ComponentModel;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;

namespace FeiqLight
{
    internal static class WebpPreview
    {
        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        private delegate int ReadSize(byte[] data, int length, out int width, out int height);

        [UnmanagedFunctionPointer(CallingConvention.Cdecl)]
        private delegate int Decode(byte[] data, int length, IntPtr buffer, int stride, int width, int height);

        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern IntPtr LoadLibrary(string path);

        [DllImport("kernel32.dll", CharSet = CharSet.Ansi, ExactSpelling = true, SetLastError = true)]
        private static extern IntPtr GetProcAddress(IntPtr module, string name);

        [DllImport("kernel32.dll")]
        private static extern bool FreeLibrary(IntPtr module);

        private static readonly object gate = new object();
        private static ReadSize readSize;
        private static Decode decode;

        private static void LoadDecoder()
        {
            string resource = IntPtr.Size == 8 ? "preview-x64.dll" : "preview-x86.dll";
            string path = Path.Combine(Path.GetTempPath(), "FeiQ-WebP-" + Guid.NewGuid().ToString("N") + ".dll");
            byte[] library;
            using (Stream input = typeof(WebpPreview).Assembly.GetManifestResourceStream("FeiqLight." + resource))
            {
                if (input == null) throw new IOException("安装包缺少 WebP 解码器。");
                using (var reader = new BinaryReader(input)) library = reader.ReadBytes((int)input.Length);
            }
            IntPtr module = IntPtr.Zero;
            using (var output = new FileStream(path, FileMode.CreateNew, FileAccess.Write, FileShare.None))
                output.Write(library, 0, library.Length);
            try
            {
                // 从核对内容到系统加载完成一直持有只读句柄，拒绝同名替换。
                using (var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read))
                using (var reader = new BinaryReader(file))
                {
                    if (file.Length != library.Length || !reader.ReadBytes(library.Length).SequenceEqual(library))
                        throw new IOException("WebP 解码器校验失败。");
                    module = LoadLibrary(path);
                    if (module == IntPtr.Zero) throw new Win32Exception();
                }
                readSize = Marshal.GetDelegateForFunctionPointer<ReadSize>(GetProcAddress(module, "PreviewSize"));
                decode = Marshal.GetDelegateForFunctionPointer<Decode>(GetProcAddress(module, "PreviewDecode"));
                AppDomain.CurrentDomain.ProcessExit += delegate
                {
                    lock (gate)
                    {
                        FreeLibrary(module);
                        decode = null;
                        RemoveLibrary(path);
                    }
                };
            }
            catch
            {
                if (module != IntPtr.Zero) FreeLibrary(module);
                RemoveLibrary(path);
                throw;
            }
        }

        private static void RemoveLibrary(string path)
        {
            try { File.Delete(path); }
            catch (IOException error) { System.Diagnostics.Trace.TraceWarning(error.Message); }
            catch (UnauthorizedAccessException error) { System.Diagnostics.Trace.TraceWarning(error.Message); }
        }

        internal static Bitmap Read(string path, int width, int height)
        {
            // 无损图缩放仍可能需要整幅临时像素，避免同屏多图叠加解码峰值。
            lock (gate)
            {
                byte[] data;
                using (var file = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete))
                using (var reader = new BinaryReader(file))
                {
                    if (file.Length < 12 || file.Length > 64 * 1024 * 1024) return null;
                    data = reader.ReadBytes((int)file.Length);
                }
                if (decode == null) LoadDecoder();
                int w, h;
                if (readSize(data, data.Length, out w, out h) == 0 || (long)w * h > 100000000) return null;
                double scale = Math.Min(1, Math.Min((double)width / w, (double)height / h));
                scale = Math.Min(scale, Math.Sqrt(1048576.0 / w / h));
                var image = new Bitmap(Math.Max(1, (int)(w * scale)), Math.Max(1, (int)(h * scale)));
                try
                {
                    var bounds = new Rectangle(Point.Empty, image.Size);
                    BitmapData bits = image.LockBits(bounds, ImageLockMode.ReadWrite, PixelFormat.Format32bppArgb);
                    bool success;
                    try { success = decode(data, data.Length, bits.Scan0, bits.Stride, bounds.Width, bounds.Height) != 0; }
                    finally { image.UnlockBits(bits); }
                    if (success) return image;
                }
                catch
                {
                    image.Dispose();
                    throw;
                }
                image.Dispose();
                return null;
            }
        }
    }
}
