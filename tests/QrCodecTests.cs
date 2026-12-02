using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Text;

namespace FeiqLight.Tests
{
    internal static class QrCodecTests
    {
        private static int passed;
        private static void Check(bool value, string message) { if (!value) throw new Exception(message); }
        private static void Run(string name, Action action) { action(); passed++; Console.WriteLine("PASS " + name); }
        private static string Pair(int count)
        {
            return "feiq://pair/v1?id=" + new string('a', 32) + "&fp=" + new string('b', 64) + "&ep=" +
                String.Join(",", Enumerable.Range(1, count).Select(i => "192.168." + i + ".123:2425"));
        }
        private static int Main(string[] args)
        {
            try
            {
                string directory = args[1]; Directory.CreateDirectory(directory);
                if (args[0] == "read-java")
                {
                    foreach (string file in Directory.GetFiles(directory, "java-*.png"))
                        using (var image = new Bitmap(file))
                            Check(QrDecoder.Decode(image) == File.ReadAllText(Path.ChangeExtension(file, ".txt"), Encoding.UTF8), "Java → Windows " + file);
                    Console.WriteLine("PASS Java → Windows " + Directory.GetFiles(directory, "java-*.png").Length + " 张真实 PNG");
                    return 0;
                }
                string[] texts = Enumerable.Range(1, 4).Select(Pair).Concat(new[] { "飞Q 中文 / English / 😀", new string('x', 1024) }).ToArray();
                for (int i = 0; i < texts.Length; i++)
                {
                    int index = i; string text = texts[i];
                    Run("编码/解码/四模块安静区 " + i, delegate
                    {
                        bool[,] modules = QrEncoder.Encode(text); int size = modules.GetLength(0);
                        for (int y = 0; y < size; y++) for (int x = 0; x < size; x++)
                            if (x < 4 || y < 4 || x >= size - 4 || y >= size - 4) Check(!modules[y, x], "安静区被污染");
                        using (Bitmap image = QrEncoder.CreateBitmap(text, 640))
                        {
                            Check(QrDecoder.Decode(image) == text, "自闭环不一致");
                            image.Save(Path.Combine(directory, "windows-" + index + ".png"), ImageFormat.Png);
                            File.WriteAllText(Path.Combine(directory, "windows-" + index + ".txt"), text, new UTF8Encoding(false));
                        }
                    });
                }
                Run("旋转、镜像、反色、透视、低对比和背景定位", delegate
                {
                    string text = Pair(4);
                    using (Bitmap original = QrEncoder.CreateBitmap(text, 480))
                    {
                        foreach (RotateFlipType rotation in new[] { RotateFlipType.Rotate90FlipNone, RotateFlipType.Rotate180FlipNone, RotateFlipType.Rotate270FlipNone, RotateFlipType.RotateNoneFlipX })
                            using (var changed = (Bitmap)original.Clone()) { changed.RotateFlip(rotation); Check(QrDecoder.Decode(changed) == text, "旋转/镜像 " + rotation); }
                        using (var inverted = (Bitmap)original.Clone())
                        {
                            for (int y = 0; y < inverted.Height; y++) for (int x = 0; x < inverted.Width; x++)
                                inverted.SetPixel(x, y, inverted.GetPixel(x, y).R == 0 ? Color.White : Color.Black);
                            Check(QrDecoder.Decode(inverted) == text, "反色");
                        }
                        using (var low = (Bitmap)original.Clone())
                        {
                            for (int y = 0; y < low.Height; y++) for (int x = 0; x < low.Width; x++)
                            { int tone = low.GetPixel(x, y).R == 0 ? 95 : 185; low.SetPixel(x, y, Color.FromArgb(tone, tone, tone)); }
                            Check(QrDecoder.Decode(low) == text, "低对比");
                        }
                        using (var scene = new Bitmap(800, 700))
                        {
                            using (Graphics g = Graphics.FromImage(scene))
                            {
                                g.Clear(Color.LightGray); g.InterpolationMode = InterpolationMode.Bilinear;
                                g.DrawImage(original, new[] { new Point(120, 80), new Point(650, 125), new Point(160, 590) });
                            }
                            Check(QrDecoder.Decode(scene) == text, "背景和倾斜定位");
                            scene.Save(Path.Combine(directory, "windows-scene.png"), ImageFormat.Png);
                            File.WriteAllText(Path.Combine(directory, "windows-scene.txt"), text, new UTF8Encoding(false));
                        }
                    }
                });
                Run("空白、损坏数据和输入限额", delegate
                {
                    using (var blank = new Bitmap(300, 300)) Check(QrDecoder.Decode(blank) == null, "空白误识别");
                    foreach (string invalid in new[] { "", new string('x', 1025), "\ud800" })
                    {
                        bool rejected = false; try { QrEncoder.Encode(invalid); } catch (ArgumentException) { rejected = true; }
                        Check(rejected, "非法文本未拒绝");
                    }
                    bool badSize = false; try { QrDecoder.Decode(new byte[1], Int32.MaxValue, 2); } catch (ArgumentException) { badSize = true; }
                    Check(badSize, "非法尺寸未拒绝");
                });
                Console.WriteLine("RESULT Windows QR tests=" + passed + " failures=0"); return 0;
            }
            catch (Exception error) { Console.Error.WriteLine(error); return 1; }
        }
    }
}
