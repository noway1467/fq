using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Threading;
using System.Windows.Forms;

namespace FeiqLight.Tests
{
    internal static class MediaPreviewRegressionTests
    {
        private static string directory;
        private static int passed;
        private static int failed;

        [STAThread]
        public static int Main()
        {
            Console.OutputEncoding = System.Text.Encoding.UTF8;
            directory = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "media-regression-data");
            Directory.CreateDirectory(directory);
            Application.EnableVisualStyles();
            Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
            Application.ThreadException += delegate(object sender, ThreadExceptionEventArgs error)
            {
                failed++;
                Console.WriteLine("FAIL UI CALLBACK " + error.Exception);
            };
            Run("WebP 有损、透明、动画首帧和损坏文件", WebpImages);
            Run("高 DPI 气泡缓存重建和实际缩略图像素", BubbleDpi);
            Run("媒体网格尺寸变更与离屏释放", GridResize);
            Run("聊天预览容量用完后仍可加载新图片", CacheCapacity);
            Run("只换背景不重置网络在线复核", BackgroundSave);
            Console.WriteLine("RESULT " + passed + " passed, " + failed + " failed");
            return failed == 0 ? 0 : 1;
        }

        private static void Run(string name, Action action)
        {
            try
            {
                action();
                passed++;
                Console.WriteLine("PASS " + name);
            }
            catch (Exception failure)
            {
                failed++;
                Console.WriteLine("FAIL " + name + " " + failure);
            }
        }

        private static void Check(bool condition, string reason)
        {
            if (!condition) throw new InvalidOperationException(reason);
        }

        private static void Pump(Func<bool> ready)
        {
            Stopwatch watch = Stopwatch.StartNew();
            while (!ready() && watch.ElapsedMilliseconds < 10000)
            {
                Application.DoEvents();
                Thread.Sleep(10);
            }
            Check(ready(), "等待实际界面回调超时");
        }

        private static void WebpImages()
        {
            // 独立编码的 VP8、含透明度的 VP8L、首帧绿色而末帧红色的动画。
            string file = Path.Combine(directory, "中文 English 图片.WEBP");
            File.WriteAllBytes(file, Convert.FromBase64String(
                "UklGRnYAAABXRUJQVlA4IGoAAABwCACdASp4ALQAPpFIoUylpCMiIGgAsBIJaW7hdflwAADuh1VJsmIdVSbJiHVUmyYh1VJs" +
                "mIdVSbJiHVUmyYh1VJsmIdVSbJiHVTYAAP7/J4f//9QZ/4mz/ibPnt//oUbKJfMAAAAAAAAA"));
            using (Bitmap picture = MediaPreview.Thumbnail(file, 64, 60))
            {
                Check(picture != null && picture.Size == new Size(40, 60), "有损图未按比例缩放");
                Color color = picture.GetPixel(20, 30);
                Check(color.B > 190 && color.R < 40 && color.A == 255, "有损图蓝色通道异常");
            }
            File.WriteAllBytes(file, Convert.FromBase64String("UklGRh4AAABXRUJQVlA4TBEAAAAvH8ADEAdQm64Xon+BiOh/AAA="));
            using (Bitmap picture = MediaPreview.Thumbnail(file))
            {
                Check(picture != null && picture.Size == new Size(32, 16), "无损图解码失败");
                Color color = picture.GetPixel(8, 8);
                Check(color.A >= 126 && color.A <= 129 && color.R == 235 && color.B == 16, "透明度或颜色异常");
            }
            File.WriteAllBytes(file, Convert.FromBase64String(
                "UklGRoQAAABXRUJQVlA4WAoAAAACAAAAHwAAFwAAQU5JTQYAAAD/////AABBTk1GKAAAAAAAAAAAAB8AABcAACgAAAJWUDhM" +
                "DwAAAC8fwAUAB1D/iP4HIqL/AQBBTk1GKAAAAAAAAAAAAB8AABcAACgAAABWUDhMDwAAAC8fwAUABxDtj/4HIqL/AQA="));
            using (Bitmap picture = MediaPreview.Thumbnail(file))
                Check(picture != null && picture.GetPixel(16, 12).G > 245, "动画首帧错误");
            File.WriteAllBytes(file, File.ReadAllBytes(file).Take(33).ToArray());
            using (Bitmap picture = MediaPreview.Thumbnail(file)) Check(picture == null, "截断的图片未回退");
        }

        private static string Picture()
        {
            string file = Path.Combine(directory, "中文 English 长文件名截图.png");
            using (Bitmap bitmap = new Bitmap(1600, 3600))
            using (Graphics graphics = Graphics.FromImage(bitmap))
            {
                graphics.Clear(Color.SeaGreen);
                using (Font font = new Font("Segoe UI", 28))
                {
                    for (int row = 0; row < 60; row++)
                        graphics.DrawString("中文 English 0123456789", font, Brushes.White, 30, row * 60);
                }
                bitmap.Save(file, ImageFormat.Png);
            }
            return file;
        }

        private static void BubbleDpi()
        {
            string file = Picture();
            using (Form form = new Form { Location = new Point(-3200, -3200), Size = new Size(760, 760) })
            using (BubbleHistory history = new BubbleHistory { Dock = DockStyle.Fill })
            {
                form.Controls.Add(history);
                history.SetRecords(new[] { new ChatRecord
                {
                    Packet = 1, PeerId = "preview", Sender = "中文 English", State = "已收到", Time = DateTime.Now,
                    HasAttachments = true, LocalFiles = new[] { file }, AttachmentNames = new[] { Path.GetFileName(file) },
                    Transfers = new[] { new FileTransferState
                    {
                        Id = 0, Name = Path.GetFileName(file), LocalPath = file, Status = "已保存", Percent = 100
                    } }
                } });
                form.Show();
                FieldInfo dpi = typeof(Control).GetField("deviceDpi", BindingFlags.Instance | BindingFlags.NonPublic);
                FieldInfo cachedDpi = typeof(Control).Assembly.GetType("System.Windows.Forms.DpiHelper")
                    .GetField("deviceDpi", BindingFlags.Static | BindingFlags.NonPublic);
                object originalDpi = cachedDpi.GetValue(null);
                Check(dpi != null, "测试环境无法设置控件 DPI");
                var previews = (Dictionary<string, Bitmap>) typeof(BubbleHistory)
                    .GetField("previews", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(history);
                MethodInfo load = typeof(BubbleHistory).GetMethod("LoadPreview", BindingFlags.Instance | BindingFlags.NonPublic);
                try
                {
                    foreach (int value in new[] { 96, 144, 192 })
                    {
                        // 本测试进程未开启 WinForms DPI 消息处理，DeviceDpi 使用该内部缓存。
                        cachedDpi.SetValue(null, (double) value);
                        dpi.SetValue(history, value);
                        Check(history.DeviceDpi == value, "控件 DPI 未生效");
                        load.Invoke(history, new object[] { file });
                        Pump(() => previews.ContainsKey(file));
                        Bitmap bitmap = previews[file];
                        Check(bitmap != null && bitmap.Height >= 320 * value / 96, "较小缩略图被永久复用：" + value);
                        Check((long) bitmap.Width * bitmap.Height <= 1048576, "缩略图像素超过限额");
                        Console.WriteLine("DPI " + value + " decoded " + bitmap.Width + "x" + bitmap.Height);
                        foreach (bool dark in new[] { false, true })
                        {
                            Theme.Configure(dark, "blue");
                            using (Bitmap rendering = new Bitmap(history.Width, history.Height))
                            {
                                history.DrawToBitmap(rendering, history.ClientRectangle);
                                rendering.Save(Path.Combine(directory, "chat-" + value + "-" + dark + ".png"),
                                    ImageFormat.Png);
                            }
                        }
                    }
                }
                finally { cachedDpi.SetValue(null, originalDpi); }
            }
        }

        private static void GridResize()
        {
            using (Form form = new Form { Location = new Point(-3200, -3200), Size = new Size(1000, 900) })
            using (MediaBrowserGrid grid = new MediaBrowserGrid())
            {
                Panel tile = new Panel { Size = new Size(660, 700) };
                PictureBox picture = new PictureBox { Size = new Size(600, 640) };
                tile.Controls.Add(picture);
                grid.Controls.Add(tile);
                form.Controls.Add(grid);
                grid.Register(picture, Picture());
                form.Show();
                Pump(() => picture.Image != null);
                Image old = picture.Image;
                picture.Size = new Size(320, 320);
                Pump(() => picture.Image != null && !Object.ReferenceEquals(old, picture.Image));
                grid.Visible = false;
                Pump(() => picture.Image == null);
                grid.Visible = true;
                Pump(() => picture.Image != null);
                picture.Image.Dispose();
                picture.Image = null;
            }
        }

        private static void CacheCapacity()
        {
            string path = Picture();
            using (Form form = new Form { Location = new Point(-3200, -3200), Size = new Size(600, 600) })
            using (BubbleHistory history = new BubbleHistory { Dock = DockStyle.Fill })
            {
                form.Controls.Add(history);
                form.Show();
                MethodInfo load = typeof(BubbleHistory).GetMethod("LoadPreview", BindingFlags.Instance | BindingFlags.NonPublic);
                var previews = (Dictionary<string, Bitmap>) typeof(BubbleHistory)
                    .GetField("previews", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(history);
                load.Invoke(history, new object[] { path });
                Pump(() => previews.ContainsKey(path));
                string seed = Path.Combine(directory, "small-cache.png");
                using (Bitmap bitmap = new Bitmap(8, 8)) bitmap.Save(seed, ImageFormat.Png);
                for (int index = 1; index < 64; index++)
                {
                    string old = Path.Combine(directory, "old-cached-" + index + ".png");
                    File.Copy(seed, old, true);
                    load.Invoke(history, new object[] { old });
                    Pump(() => previews.ContainsKey(old));
                }
                string next = Path.Combine(directory, "next-image.png");
                File.Copy(path, next, true);
                load.Invoke(history, new object[] { next });
                Pump(() => previews.ContainsKey(next));
                Check(previews.Count <= 64, "新增图片后缓存超过容量");
                Check(!previews.ContainsKey(path), "没有淘汰最早未使用的位图");
                var dimensions = (Dictionary<string, Size>) typeof(BubbleHistory)
                    .GetField("previewSizes", BindingFlags.Instance | BindingFlags.NonPublic).GetValue(history);
                Check(dimensions.ContainsKey(path), "淘汰位图丢失已测量的图片比例");
                load.Invoke(history, new object[] { path });
                Pump(() => previews.ContainsKey(path));
                Check(previews.Count <= 64, "返回旧图片后缓存超限");
                Console.WriteLine("CACHE " + previews.Count + " entries; new image " + previews[next].Size);
            }
        }

        private static void BackgroundSave()
        {
            Theme.Configure(false, "blue");
            LocalStore store = new LocalStore(Path.Combine(directory, "background-settings"));
            AppSettings settings = new AppSettings
            {
                CloseToTray = false, Notifications = false, ReceiveFolder = Path.Combine(store.Root, "received")
            };
            int port = LoopbackPorts.Chat();
            using (LanService network = new LanService(settings, port, true, "background-settings"))
            using (MainForm main = new MainForm(network, store))
            using (var timer = new System.Windows.Forms.Timer { Interval = 100 })
            {
                network.Start();
                main.Location = new Point(-3200, -3200);
                main.Show();
                main.NetworkStarted();
                Application.DoEvents();
                FieldInfo verify = typeof(LanService).GetField("verifyFrom", BindingFlags.Instance | BindingFlags.NonPublic);
                object previous = verify.GetValue(network);
                timer.Tick += delegate
                {
                    SettingsDialog dialog = Application.OpenForms.OfType<SettingsDialog>().FirstOrDefault();
                    if (dialog == null) return;
                    timer.Stop();
                    List<Control> controls = Controls(dialog);
                    controls.OfType<Button>().First(button => button.Text == "外观").PerformClick();
                    controls.OfType<Button>().First(button => button.Text.EndsWith("流线")).PerformClick();
                    controls.OfType<Button>().First(button => button.Text == "保存").PerformClick();
                };
                timer.Start();
                main.OpenSettings();
                Application.DoEvents();
                Check(network.Settings.ChatBackground == "lines", "没有实际保存背景");
                Check(previous.Equals(verify.GetValue(network)), "只换背景触发了全网在线复核");
                main.ExitApplication();
            }
        }

        private static List<Control> Controls(Control root)
        {
            var result = new List<Control> { root };
            foreach (Control child in root.Controls) result.AddRange(Controls(child));
            return result;
        }

    }
}
